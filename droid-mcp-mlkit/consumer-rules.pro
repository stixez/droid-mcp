# Consumer R8 rules for droid-mcp-mlkit, applied to the host app's minified build.
#
# ML Kit creates its registrars by name. Its own rule keeps the classes but not their constructors,
# which R8 no longer implies (AGP 9). Without them every ML Kit tool fails in release builds.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
