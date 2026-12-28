# JNI bridge — wajib
-keep class com.khotib.socksvpn.TProxyNative { *; }

# Service entry points
-keep class com.khotib.socksvpn.SocksVpnService { *; }
-keep class com.khotib.socksvpn.VpnTileService { *; }
-keep class com.khotib.socksvpn.MainActivity { *; }

# Listener interface
-keep interface com.khotib.socksvpn.SocksVpnService$StateListener { *; }