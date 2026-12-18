-- Only the home network (and the router itself) may read the wallpapers.
local ip = ngx.var.remote_addr or ""
if not (ip:match("^192%.168%.8%.") or ip == "127.0.0.1") then
    return ngx.exit(403)
end
