package com.wesbos.homehq;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.media.ExifInterface;
import android.media.FaceDetector;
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
  private volatile boolean wallFill = false;
  /** Whether the last wallpaper fills the screen; only those drift with a slow zoom. */
  private volatile boolean lastFilled = true;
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

  /**
   * true: landscape and square pictures fill the screen, cropped around the faces it finds (or a
   * little above the middle); false: only pictures close to the screen's shape fill it. Portraits
   * always show whole.
   */
  void setWallFill(boolean fill) {
    wallFill = fill;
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

  private volatile String theme = "";

  /** Dashboard theme name: the animated background (and "colour only") uses its colours. */
  void setTheme(String name) {
    theme = name == null ? "" : name;
    final String js = "setTheme(" + JSONObject.quote(theme) + ")";
    view.post(() -> view.evaluateJavascript(js, null));
  }

  void show() {
    if (showing) return;
    view.evaluateJavascript("setTheme(" + JSONObject.quote(theme) + ")", null);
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
            final String js = "setWall(" + JSONObject.quote(data) + "," + lastFilled + ")";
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
      boolean[] filled = new boolean[1];
      byte[] jpeg = render(file, screenW, screenH, wallFill, filled);
      lastFilled = filled[0];
      return "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
    } finally {
      file.delete();
    }
  }

  /**
   * Scales a picture to the screen, turned upright by its EXIF orientation. A picture close to the
   * screen's shape, or with fillAll any landscape or square one, fills the screen and the crop keeps
   * the faces it finds (without faces, a little above the middle, where people and horizons usually
   * are). Portraits, and with fillAll off other shapes, show whole over a blurred, darker copy.
   * filled[0] tells which of the two it drew.
   */
  static byte[] render(File file, int w, int h, boolean fillAll, boolean[] filled) throws IOException {
    int rotate = 0;
    try {
      switch (new ExifInterface(file.getPath()).getAttributeInt(
          ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        case ExifInterface.ORIENTATION_ROTATE_90: rotate = 90; break;
        case ExifInterface.ORIENTATION_ROTATE_180: rotate = 180; break;
        case ExifInterface.ORIENTATION_ROTATE_270: rotate = 270; break;
        default: break;
      }
    } catch (IOException | RuntimeException e) {
      // No readable EXIF: draw as stored.
    }
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(file.getPath(), o);
    if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("not a picture");
    boolean turned = rotate == 90 || rotate == 270;
    int pw = turned ? o.outHeight : o.outWidth, ph = turned ? o.outWidth : o.outHeight;
    float ratio = (pw / (float) ph) / (w / (float) h);
    // Portraits always show whole: filling the screen with one would crop most of it away.
    // Only 16:9 pictures (within 5 %) fill the screen unless fillAll asks for more.
    boolean fill = (ratio > 0.95f && ratio < 1.05f) || (fillAll && pw >= ph);
    float scale = fill ? Math.max(w / (float) pw, h / (float) ph)
        : Math.min(w / (float) pw, h / (float) ph);
    int sample = 1;
    while (sample * 2 * scale <= 1f) sample *= 2;
    o = new BitmapFactory.Options();
    o.inSampleSize = sample;
    Bitmap src = BitmapFactory.decodeFile(file.getPath(), o);
    if (src == null) throw new IOException("not a picture");
    if (rotate != 0) {
      Matrix m = new Matrix();
      m.postRotate(rotate);
      Bitmap r = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
      if (r != src) src.recycle();
      src = r;
    }
    Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(out);
    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    int sw = src.getWidth(), sh = src.getHeight();
    filled[0] = fill;
    if (fill) {
      canvas.drawBitmap(src, smartCrop(src, w, h), new Rect(0, 0, w, h), paint);
    } else {
      // Blur by shrinking a lot and stretching back with filtering.
      Bitmap tiny = Bitmap.createBitmap(32, Math.max(1, 32 * h / w), Bitmap.Config.ARGB_8888);
      new Canvas(tiny).drawBitmap(src, coverCrop(sw, sh, w, h, 0.5f, 0.5f),
          new Rect(0, 0, tiny.getWidth(), tiny.getHeight()), paint);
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

  /**
   * The part of the picture with the screen's shape that keeps the faces Android finds in it. With
   * no faces, the crop is centred across and sits a little above the middle (40 %) up and down.
   */
  private static Rect smartCrop(Bitmap src, int w, int h) {
    int sw = src.getWidth(), sh = src.getHeight();
    float fx = 0.5f, fy = 0.4f;
    try {
      // The face finder needs RGB_565 and an even width; a small copy is enough and quick.
      int dw = Math.min(480, sw) & ~1;
      int dh = Math.max(1, Math.round(sh * dw / (float) sw));
      Bitmap small = Bitmap.createBitmap(dw, dh, Bitmap.Config.RGB_565);
      new Canvas(small).drawBitmap(src, null, new Rect(0, 0, dw, dh),
          new Paint(Paint.FILTER_BITMAP_FLAG));
      FaceDetector.Face[] faces = new FaceDetector.Face[8];
      int n = new FaceDetector(dw, dh, faces.length).findFaces(small, faces);
      small.recycle();
      float minX = 1, maxX = 0, minY = 1, maxY = 0;
      PointF mid = new PointF();
      int found = 0;
      for (int i = 0; i < n; i++) {
        if (faces[i] == null || faces[i].confidence() < 0.4f) continue;
        faces[i].getMidPoint(mid);
        float r = faces[i].eyesDistance() * 1.5f;
        minX = Math.min(minX, (mid.x - r) / dw);
        maxX = Math.max(maxX, (mid.x + r) / dw);
        minY = Math.min(minY, (mid.y - r) / dh);
        maxY = Math.max(maxY, (mid.y + r * 1.4f) / dh);  // keep the chin and some shoulders
        found++;
      }
      if (found > 0) {
        fx = (minX + maxX) / 2;
        fy = (minY + maxY) / 2;
      }
    } catch (RuntimeException e) {
      // Keep the default framing.
    }
    return coverCrop(sw, sh, w, h, fx, fy);
  }

  /** The part of a sw×sh picture with the w:h shape, centred as near (fx, fy) as it fits. */
  private static Rect coverCrop(int sw, int sh, int w, int h, float fx, float fy) {
    if (sw * (long) h > sh * (long) w) {
      int cw = (int) (sh * (long) w / h);
      int x = Math.max(0, Math.min(sw - cw, Math.round(fx * sw - cw / 2f)));
      return new Rect(x, 0, x + cw, sh);
    }
    int ch = (int) (sw * (long) h / w);
    int y = Math.max(0, Math.min(sh - ch, Math.round(fy * sh - ch / 2f)));
    return new Rect(0, y, sw, y + ch);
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
      + "html,body{margin:0;height:100%;overflow:hidden;background:var(--bg);font-family:Lato,Roboto,sans-serif;transition:background 1s}\n"
      + "/* Colours of the dashboard theme (setTheme). Default: Grafite & Âmbar. */\n"
      + ":root{--bg:#0d0e10;--c1:rgba(58,61,68,.9);--c2:rgba(40,42,48,.9);--c3:rgba(255,181,71,.16)}\n"
      + ".blob{position:absolute;border-radius:50%;will-change:transform}\n"
      + ".b1{width:95vw;height:95vw;left:-30vw;top:-40vw;background:radial-gradient(circle,var(--c1) 0%,transparent 70%);animation:m1 38s ease-in-out infinite alternate}\n"
      + ".b2{width:85vw;height:85vw;right:-25vw;bottom:-40vw;background:radial-gradient(circle,var(--c2) 0%,transparent 70%);animation:m2 46s ease-in-out infinite alternate}\n"
      + ".b3{width:60vw;height:60vw;left:30vw;top:15vh;background:radial-gradient(circle,var(--c3) 0%,transparent 70%);animation:m3 54s ease-in-out infinite alternate}\n"
      + "@keyframes m1{to{transform:translate(30vw,25vh) scale(1.15)}}\n"
      + "@keyframes m2{to{transform:translate(-35vw,-20vh) scale(.9)}}\n"
      + "@keyframes m3{to{transform:translate(-25vw,-15vh) scale(1.3)}}\n"
      + ".wall{position:absolute;inset:0;overflow:hidden;opacity:0}\n"
      + ".wall.on{opacity:1}\n"
      + ".wall .g{position:absolute;inset:0;background-size:cover;background-position:center;will-change:transform}\n"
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
      + "<div class=\"blob b1\"></div><div class=\"blob b2\"></div><div class=\"blob b3\"></div><div class=\"wall\" id=\"wa\"><div class=\"g\"></div></div><div class=\"wall\" id=\"wb\"><div class=\"g\"></div></div><div id=\"art\"></div><div id=\"shade\"></div>\n"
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
      + "var wl=[document.getElementById('wa'),document.getElementById('wb')],wi=0,fxLast=-1,shown=false;\n"
      + "function stop(e){if(e.getAnimations)e.getAnimations().forEach(function(x){x.cancel()})}\n"
      + "function R(a,b){return a+Math.random()*(b-a)}\n"
      + "// Transitions between pictures (n = new, on top; o = old, underneath). Only opacity, transform and\n"
      + "// clip-path, which the GPU animates smoothly even on a small frame.\n"
      + "var FX=[\n"
      + " function(n){n.animate([{opacity:0},{opacity:1}],{duration:3500,easing:'ease-in-out'})},\n"
      + " function(n){n.animate([{opacity:0,transform:'scale(1.18)'},{opacity:1,transform:'scale(1)'}],{duration:3000,easing:'cubic-bezier(.2,.7,.2,1)'})},\n"
      + " function(n){var x=R(20,80)+'% ',y=R(25,75)+'%';n.animate([{clipPath:'circle(0% at '+x+y+')'},{clipPath:'circle(150% at '+x+y+')'}],{duration:3200,easing:'cubic-bezier(.55,.05,.35,1)'})},\n"
      + " function(n){var r=Math.random()<.5;n.animate(r?[{clipPath:'polygon(0 0,0% 0,-45% 100%,0 100%)'},{clipPath:'polygon(0 0,145% 0,100% 100%,0 100%)'}]\n"
      + "   :[{clipPath:'polygon(100% 0,100% 0,145% 100%,100% 100%)'},{clipPath:'polygon(100% 0,-45% 0,0% 100%,100% 100%)'}],{duration:2800,easing:'cubic-bezier(.65,0,.35,1)'})},\n"
      + " function(n){n.animate([{clipPath:'inset(0 50% 0 50%)',opacity:.6},{clipPath:'inset(0 0% 0 0%)',opacity:1}],{duration:2600,easing:'cubic-bezier(.65,0,.35,1)'})},\n"
      + " function(n,o){var d=Math.random()<.5?1:-1,e={duration:2600,easing:'cubic-bezier(.65,0,.35,1)'};\n"
      + "   n.animate([{transform:'translateX('+(100*d)+'%)'},{transform:'translateX(0)'}],e);\n"
      + "   o.animate([{transform:'translateX(0)',opacity:1},{transform:'translateX('+(-35*d)+'%)',opacity:.3}],{duration:2600,easing:e.easing,fill:'forwards'})}\n"
      + "];\n"
      + "function kenBurns(g){var zin=Math.random()<.5,s0=zin?1:1.12,s1=zin?1.12:1;\n"
      + " g.style.transformOrigin=R(15,85)+'% '+R(20,80)+'%';\n"
      + " g.animate([{transform:'scale('+s0+')'},{transform:'scale('+s1+')'}],{duration:90000,easing:'linear',fill:'forwards'})}\n"
      + "function setWall(src,move){\n"
      + " if(!src){wl.forEach(function(w){stop(w);stop(w.firstChild);w.className='wall'});shown=false;document.body.classList.remove('walls');return}\n"
      + " var im=new Image();im.onload=function(){var n=wl[wi^1],o=wl[wi],g=n.firstChild;\n"
      + "  stop(n);stop(g);g.style.backgroundImage='url(\"'+src+'\")';a.parentNode.insertBefore(n,a);n.className='wall on';\n"
      + "  if(move!==false)kenBurns(g);else g.style.transform='none';\n"
      + "  var i=0;if(shown){do{i=Math.floor(Math.random()*FX.length)}while(i===fxLast&&FX.length>1)}\n"
      + "  fxLast=i;FX[i](n,o);shown=true;wi^=1;\n"
      + "  setTimeout(function(){if(o!==wl[wi]){stop(o);stop(o.firstChild);o.className='wall'}},3800);\n"
      + "  document.body.classList.add('walls')};im.src=src}\n"
      + "var THEMES={grafite:{bg:'#0d0e10',c1:'rgba(58,61,68,.9)',c2:'rgba(40,42,48,.9)',c3:'rgba(255,181,71,.16)'}};\n"
      + "function setTheme(n){var t=THEMES[n]||THEMES.grafite,r=document.documentElement.style;for(var k in t)r.setProperty('--'+k,t[k])}\n"
      + "tick();setInterval(tick,1000);setInterval(drift,60000);\n"
      + "</script></body></html>\n"
      + "\n";
}
