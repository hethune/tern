# gomobile resolves JNI, generated callbacks and interface implementations by name.
-keep class go.** { *; }
-keep class io.nekohasekai.libbox.** { *; }

# Gson reads the encrypted profile format written by unminified versions of Tern.
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class dev.surgebridge.app.data.SavedProfile { *; }
-keep class dev.surgebridge.app.data.CachedResource { *; }
-keep class dev.surgebridge.core.RuntimeOverrides { *; }
-keep class dev.surgebridge.core.AppOverride { *; }
-keep class dev.surgebridge.core.DomainOverride { *; }
-keep enum dev.surgebridge.core.RoutingMode { *; }
-keep enum dev.surgebridge.core.Ipv6Mode { *; }

# WorkManager persists the worker class name across app upgrades.
-keep class dev.surgebridge.app.data.ResourceUpdateWorker { public <init>(...); }
