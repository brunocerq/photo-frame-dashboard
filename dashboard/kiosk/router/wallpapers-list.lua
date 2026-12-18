-- One picture file name per line, hidden files left out.
local p = io.popen("ls -1 /mnt/sda1/Wallpapers 2>/dev/null")
if p then
    for name in p:lines() do
        local low = name:lower()
        if name:sub(1, 1) ~= "." and (low:match("%.jpe?g$") or low:match("%.png$") or low:match("%.webp$")) then
            ngx.say(name)
        end
    end
    p:close()
end
