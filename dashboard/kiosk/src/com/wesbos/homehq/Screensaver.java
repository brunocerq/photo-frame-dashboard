package com.wesbos.homehq;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.webkit.WebView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Screensaver after a few idle minutes: a large clock and date on a slowly moving background.
 * When a Spotify refresh token is saved and something is playing, the blurred album cover becomes
 * the background and the track shows under the date. When nothing plays and a wallpaper server is
 * set, random pictures from it fill the background instead. The page is built in, so it needs no
 * network for the clock itself.
 */
final class Screensaver {
  private static final String TAG = "HomeHQ";
  // Returns {"accessToken": ...} for {"refreshToken": ...}; the owner's own token service.
  static final String AUTH_URL = "https://api.bmc-hosting.com/spotify-auth/";
  private static final String NOW_PLAYING = "https://api.spotify.com/v1/me/player/currently-playing";
  private static final long POLL_MS = 15000;
  private static final long TOKEN_TTL_MS = 50 * 60 * 1000L;
  // Wallpapers: the server answers GET <base>list with one file name per line, and GET <base><name>.
  private static final long LIST_TTL_MS = 30 * 60 * 1000L;
  private static final long WALL_RETRY_MS = 30 * 1000L;
  private static final long WALL_MAX_BYTES = 40L * 1024 * 1024;

  private final WebView view;
  private volatile boolean showing;
  private volatile String refreshToken;
  private String accessToken;
  private long accessUntil;
  private Thread poller;
  private volatile boolean playing;
  private volatile String wallBase;
  private volatile long wallEveryMs = 60000;
  private Thread waller;
  private final File cacheDir;
  private final int screenW, screenH;
  private List<String> wallList = new ArrayList<>();
  private long wallListAt;
  private final List<String> wallBag = new ArrayList<>();
  private String lastWall;

  Screensaver(Activity activity) {
    cacheDir = activity.getCacheDir();
    DisplayMetrics dm = activity.getResources().getDisplayMetrics();
    screenW = Math.max(dm.widthPixels, dm.heightPixels);
    screenH = Math.min(dm.widthPixels, dm.heightPixels);
    view = new WebView(activity);
    view.getSettings().setJavaScriptEnabled(true);
    view.setBackgroundColor(Color.rgb(20, 8, 6));
    view.setVisibility(View.GONE);
    view.setFocusable(false);
    view.loadDataWithBaseURL("https://homehq.invalid/", HTML, "text/html", "utf-8", null);
    view.onPause();
  }

  View getView() { return view; }

  boolean isShowing() { return showing; }

  void setRefreshToken(String token) {
    refreshToken = token == null || token.isEmpty() ? null : token;
    accessToken = null;
  }

  /** Base URL of the wallpaper server (ends with /), or null for the plain animated background. */
  void setWallpapers(String base, int everySeconds) {
    if (base != null && !base.isEmpty() && !base.endsWith("/")) base += "/";
    boolean changed = base == null ? wallBase != null : !base.equals(wallBase);
    wallBase = base == null || base.isEmpty() ? null : base;
    wallEveryMs = Math.max(10, everySeconds) * 1000L;
    if (changed) {
      synchronized (wallBag) {
        wallList = new ArrayList<>();
        wallListAt = 0;
        wallBag.clear();
      }
      if (wallBase == null) view.post(() -> view.evaluateJavascript("setWall(null)", null));
      if (showing) {
        stopWaller();
        startWaller();
      }
    }
  }

  void show() {
    if (showing) return;
    showing = true;
    view.onResume();
    view.setVisibility(View.VISIBLE);
    Log.i(TAG, "Screensaver on");
    poller = new Thread(this::pollLoop, "screensaver-spotify");
    poller.setDaemon(true);
    poller.start();
    startWaller();
  }

  private void startWaller() {
    if (wallBase == null || waller != null) return;
    waller = new Thread(this::wallLoop, "screensaver-wallpapers");
    waller.setDaemon(true);
    waller.setPriority(Thread.MIN_PRIORITY);
    waller.start();
  }

  private void stopWaller() {
    if (waller != null) waller.interrupt();
    waller = null;
  }

  void hide() {
    if (!showing) return;
    showing = false;
    if (poller != null) poller.interrupt();
    poller = null;
    stopWaller();
    view.setVisibility(View.GONE);
    view.onPause();
    Log.i(TAG, "Screensaver off");
  }

  void destroy() {
    hide();
    view.destroy();
  }

  private void pollLoop() {
    while (showing) {
      String[] track = null;
      if (refreshToken != null) {
        try {
          track = nowPlaying();
        } catch (InterruptedException e) {
          return;
        } catch (Exception e) {
          // Network down, clock not set yet after a power cut, or a revoked token: plain background.
          Log.w(TAG, "Screensaver: no Spotify info (" + e.getClass().getSimpleName() + ")");
        }
      }
      playing = track != null;
      final String js = track == null ? "setTrack(null)"
          : "setTrack(" + JSONObject.quote(track[0]) + "," + JSONObject.quote(track[1]) + ","
              + JSONObject.quote(track[2]) + ")";
      view.post(() -> { if (showing) view.evaluateJavascript(js, null); });
      try {
        Thread.sleep(POLL_MS);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  /** {image url, title, artists} of what is playing now, or null when nothing plays. */
  private String[] nowPlaying() throws Exception {
    HttpURLConnection c = open(NOW_PLAYING);
    c.setRequestProperty("Authorization", "Bearer " + token());
    int code = c.getResponseCode();
    if (code == 401) { accessToken = null; return null; }
    if (code != 200) return null; // 204: nothing playing
    JSONObject r = new JSONObject(read(c.getInputStream()));
    if (!r.optBoolean("is_playing")) return null;
    JSONObject item = r.optJSONObject("item");
    if (item == null) return null;
    JSONObject album = item.optJSONObject("album");
    // Largest cover (first, 640 px): the background is only lightly blurred, so it must stay sharp.
    JSONArray images = album != null ? album.optJSONArray("images") : item.optJSONArray("images");
    if (images == null || images.length() == 0) return null;
    String image = images.getJSONObject(0).optString("url");
    StringBuilder artists = new StringBuilder();
    JSONArray list = item.optJSONArray("artists");
    for (int i = 0; list != null && i < list.length(); i++) {
      if (artists.length() > 0) artists.append(", ");
      artists.append(list.getJSONObject(i).optString("name"));
    }
    return new String[] {image, item.optString("name"), artists.toString()};
  }

  private String token() throws Exception {
    if (accessToken != null && SystemClock.elapsedRealtime() < accessUntil) return accessToken;
    HttpURLConnection c = open(AUTH_URL);
    c.setRequestMethod("POST");
    c.setDoOutput(true);
    c.setRequestProperty("Content-Type", "application/json");
    byte[] body = new JSONObject().put("refreshToken", refreshToken).toString().getBytes("UTF-8");
    try (OutputStream out = c.getOutputStream()) {
      out.write(body);
    }
    int code = c.getResponseCode();
    if (code != 200) throw new java.io.IOException("token service answered " + code);
    accessToken = new JSONObject(read(c.getInputStream())).getString("accessToken");
    accessUntil = SystemClock.elapsedRealtime() + TOKEN_TTL_MS;
    return accessToken;
  }

  /** Shows a new random wallpaper right away, then every wallEveryMs while nothing plays. */
  private void wallLoop() {
    Thread me = Thread.currentThread();
    while (showing && waller == me) {
      long wait = wallEveryMs;
      if (!playing) {
        try {
          String data = nextWallpaper();
          if (data != null) {
            final String js = "setWall(" + JSONObject.quote(data) + ")";
            view.post(() -> { if (showing) view.evaluateJavascript(js, null); });
          } else {
            wait = Math.min(wait, WALL_RETRY_MS);
          }
        } catch (InterruptedException e) {
          return;
        } catch (Throwable e) {
          // Router or disk away, or a picture Android can't read: keep the current background.
          Log.w(TAG, "Screensaver: no wallpaper (" + e.getClass().getSimpleName() + ")");
          wait = Math.min(wait, WALL_RETRY_MS);
        }
      }
      try {
        Thread.sleep(wait);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  /** A random picture from the server, scaled for the screen, as a JPEG data URL. */
  private String nextWallpaper() throws Exception {
    String base = wallBase;
    if (base == null) return null;
    String name;
    synchronized (wallBag) {
      if (wallList.isEmpty() || SystemClock.elapsedRealtime() - wallListAt > LIST_TTL_MS) {
        List<String> list = new ArrayList<>();
        for (String line : read(open(base + "list").getInputStream()).split("\n")) {
          line = line.trim();
          if (!line.isEmpty()) list.add(line);
        }
        wallList = list;
        wallListAt = SystemClock.elapsedRealtime();
        wallBag.retainAll(list);
      }
      if (wallList.isEmpty()) return null;
      if (wallBag.isEmpty()) {
        // Every picture once, in random order, before any repeats.
        wallBag.addAll(wallList);
        Collections.shuffle(wallBag);
        if (wallBag.size() > 1 && wallBag.get(wallBag.size() - 1).equals(lastWall)) {
          Collections.swap(wallBag, 0, wallBag.size() - 1);
        }
      }
      name = wallBag.remove(wallBag.size() - 1);
      lastWall = name;
    }
    File file = new File(cacheDir, "wallpaper.tmp");
    try {
      HttpURLConnection c = open(base + URLEncoder.encode(name, "UTF-8").replace("+", "%20"));
      c.setReadTimeout(20000);
      if (c.getResponseCode() != 200) throw new IOException("wallpaper answered " + c.getResponseCode());
      long total = 0;
      try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file)) {
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) {
          if (Thread.interrupted()) throw new InterruptedException();
          total += n;
          if (total > WALL_MAX_BYTES) throw new IOException("wallpaper too large");
          out.write(buf, 0, n);
        }
      }
      byte[] jpeg = render(file, screenW, screenH);
      return "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
    } finally {
      file.delete();
    }
  }

  /**
   * Scales a picture to the screen. Pictures close to the screen's shape fill it (cropping the
   * edges); others, such as portraits, show whole over a blurred, darker copy of themselves.
   */
  static byte[] render(File file, int w, int h) throws IOException {
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(file.getPath(), o);
    if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("not a picture");
    float ratio = (o.outWidth / (float) o.outHeight) / (w / (float) h);
    boolean fill = ratio > 0.8f && ratio < 1.25f;
    float scale = fill ? Math.max(w / (float) o.outWidth, h / (float) o.outHeight)
        : Math.min(w / (float) o.outWidth, h / (float) o.outHeight);
    int sample = 1;
    while (sample * 2 * scale <= 1f) sample *= 2;
    o = new BitmapFactory.Options();
    o.inSampleSize = sample;
    Bitmap src = BitmapFactory.decodeFile(file.getPath(), o);
    if (src == null) throw new IOException("not a picture");
    Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(out);
    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    int sw = src.getWidth(), sh = src.getHeight();
    Rect crop = coverCrop(sw, sh, w, h);
    if (fill) {
      canvas.drawBitmap(src, crop, new Rect(0, 0, w, h), paint);
    } else {
      // Blur by shrinking a lot and stretching back with filtering.
      Bitmap tiny = Bitmap.createBitmap(32, Math.max(1, 32 * h / w), Bitmap.Config.ARGB_8888);
      new Canvas(tiny).drawBitmap(src, crop, new Rect(0, 0, tiny.getWidth(), tiny.getHeight()), paint);
      canvas.drawBitmap(tiny, null, new Rect(0, 0, w, h), paint);
      tiny.recycle();
      canvas.drawColor(Color.argb(110, 0, 0, 0));
      float s = Math.min(w / (float) sw, h / (float) sh);
      int dw = Math.round(sw * s), dh = Math.round(sh * s);
      int x = (w - dw) / 2, y = (h - dh) / 2;
      canvas.drawBitmap(src, null, new Rect(x, y, x + dw, y + dh), paint);
    }
    src.recycle();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    out.compress(Bitmap.CompressFormat.JPEG, 85, bytes);
    out.recycle();
    return bytes.toByteArray();
  }

  /** The centred part of a sw×sh picture with the w:h shape. */
  private static Rect coverCrop(int sw, int sh, int w, int h) {
    if (sw * (long) h > sh * (long) w) {
      int cw = (int) (sh * (long) w / h);
      return new Rect((sw - cw) / 2, 0, (sw - cw) / 2 + cw, sh);
    }
    int ch = (int) (sw * (long) h / w);
    return new Rect(0, (sh - ch) / 2, sw, (sh - ch) / 2 + ch);
  }

  private static HttpURLConnection open(String url) throws Exception {
    if (Thread.interrupted()) throw new InterruptedException();
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(8000);
    c.setReadTimeout(8000);
    return c;
  }

  private static String read(InputStream in) throws Exception {
    try (InputStream s = in) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      for (int n; (n = s.read(buf)) > 0; ) out.write(buf, 0, n);
      return out.toString("UTF-8");
    }
  }

  private static final String HTML =
      "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n"
      + "<style>\n"
      + "html,body{margin:0;height:100%;overflow:hidden;background:#2a0e08;font-family:Lato,Roboto,sans-serif}\n"
      + ".blob{position:absolute;border-radius:50%;will-change:transform}\n"
      + ".b1{width:95vw;height:95vw;left:-30vw;top:-40vw;background:radial-gradient(circle,rgba(191,54,12,1) 0%,rgba(191,54,12,.5) 35%,rgba(191,54,12,0) 70%);animation:m1 38s ease-in-out infinite alternate}\n"
      + ".b2{width:85vw;height:85vw;right:-25vw;bottom:-40vw;background:radial-gradient(circle,rgba(150,45,14,1) 0%,rgba(150,45,14,.5) 35%,rgba(150,45,14,0) 70%);animation:m2 46s ease-in-out infinite alternate}\n"
      + ".b3{width:60vw;height:60vw;left:30vw;top:15vh;background:radial-gradient(circle,rgba(220,70,24,.7) 0%,rgba(220,70,24,.3) 35%,rgba(220,70,24,0) 70%);animation:m3 54s ease-in-out infinite alternate}\n"
      + "@keyframes m1{to{transform:translate(30vw,25vh) scale(1.15)}}\n"
      + "@keyframes m2{to{transform:translate(-35vw,-20vh) scale(.9)}}\n"
      + "@keyframes m3{to{transform:translate(-25vw,-15vh) scale(1.3)}}\n"
      + ".wall{position:absolute;inset:0;background-size:cover;background-position:center;opacity:0;transition:opacity 2.5s}\n"
      + ".wall.on{opacity:1}\n"
      + "body.walls .blob{display:none}\n"
      + "#art{position:absolute;inset:-1%;background-size:cover;background-position:center;filter:blur(3px) brightness(.75);opacity:0;transition:opacity 2s}\n"
      + "body.playing #art{opacity:1}\n"
      + "#shade{position:absolute;inset:0;background:radial-gradient(ellipse at center,rgba(0,0,0,.55) 0%,rgba(0,0,0,.25) 60%,rgba(0,0,0,.25) 100%);display:none}\n"
      + "body.playing #shade,body.walls #shade{display:block}\n"
      + "body.playing .blob{display:none}\n"
      + "#clock{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);text-align:center;color:#fff;transition:left 3s ease,top 3s ease;text-shadow:0 4px 30px rgba(0,0,0,.45);white-space:nowrap}\n"
      + "#time{font-size:22vh;font-weight:700;line-height:1;font-variant-numeric:tabular-nums}\n"
      + "#time .c{animation:bl 2s steps(1) infinite}\n"
      + "@keyframes bl{50%{opacity:.25}}\n"
      + "#date{margin-top:2.5vh;font-size:5vh;color:rgba(255,255,255,.8)}\n"
      + "#track{margin-top:2vh;font-size:3.6vh;color:rgba(255,255,255,.7);max-width:80vw;overflow:hidden;text-overflow:ellipsis;display:none}\n"
      + "body.playing #track{display:block}\n"
      + "</style></head><body>\n"
      + "<div class=\"blob b1\"></div><div class=\"blob b2\"></div><div class=\"blob b3\"></div><div class=\"wall\" id=\"wa\"></div><div class=\"wall\" id=\"wb\"></div><div id=\"art\"></div><div id=\"shade\"></div>\n"
      + "<div id=\"clock\"><div id=\"time\"></div><div id=\"date\"></div><div id=\"track\"></div></div>\n"
      + "<script>\n"
      + "var t=document.getElementById('time'),d=document.getElementById('date'),c=document.getElementById('clock'),a=document.getElementById('art'),k=document.getElementById('track');\n"
      + "function p(n){return (n<10?'0':'')+n}\n"
      + "function tick(){var n=new Date();t.innerHTML=p(n.getHours())+'<span class=\"c\">:</span>'+p(n.getMinutes());\n"
      + "var s=n.toLocaleDateString('pt-PT',{weekday:'long',day:'numeric',month:'long'});d.textContent=s.charAt(0).toUpperCase()+s.slice(1)}\n"
      + "function drift(){c.style.left=(42+Math.random()*16)+'%';c.style.top=(40+Math.random()*20)+'%'}\n"
      + "function setTrack(img,title,artist){\n"
      + " if(!img){document.body.classList.remove('playing');return}\n"
      + " a.style.backgroundImage='url(\"'+img.replace(/\"/g,'%22')+'\")';\n"
      + " k.textContent='\\u266A '+title+(artist?' \\u2013 '+artist:'');\n"
      + " document.body.classList.add('playing')}\n"
      + "var wl=[document.getElementById('wa'),document.getElementById('wb')],wi=0;\n"
      + "function setWall(src){\n"
      + " if(!src){wl[0].className=wl[1].className='wall';document.body.classList.remove('walls');return}\n"
      + " var im=new Image();im.onload=function(){var n=wl[wi^1],o=wl[wi];\n"
      + "  n.style.backgroundImage='url(\"'+src+'\")';a.parentNode.insertBefore(n,a);void n.offsetWidth;n.className='wall on';wi^=1;\n"
      + "  setTimeout(function(){if(o!==wl[wi])o.className='wall'},2700);\n"
      + "  document.body.classList.add('walls')};im.src=src}\n"
      + "tick();setInterval(tick,1000);setInterval(drift,60000);\n"
      + "</script></body></html>\n"
      + "\n";
}
