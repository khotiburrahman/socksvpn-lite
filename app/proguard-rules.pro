# JNI bridge — wajib
-keep class com.khotib.socksvpn.TProxyNative { *; }

# Service entry points (manifest biasanya otomatis keep, ini untuk aman)
-keep class com.khotib.socksvpn.SocksVpnService { *; }
-keep class com.khotib.socksvpn.VpnTileService { *; }
-keep class com.khotib.socksvpn.MainActivity { *; }

# Listener interface
-keep interface com.khotib.socksvpn.SocksVpnService$StateListener { *; }