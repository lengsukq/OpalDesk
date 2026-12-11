# Android components have external names (ADB/daemon, shortcuts and saved settings).
# AGP supplies the manifest constructor rules; keep names stable across upgrades.
-keepnames class io.github.lengsukq.opaldesk.** extends android.app.Activity
-keepnames class io.github.lengsukq.opaldesk.** extends android.app.Service
-keepnames class io.github.lengsukq.opaldesk.** extends android.content.BroadcastReceiver
-keepnames class io.github.lengsukq.opaldesk.** extends android.content.ContentProvider

# Signed external DEX is compiled separately against this host ABI. Never rename,
# inline or remove its public contract, even when the host does not call a member.
-keep class io.github.lengsukq.opaldesk.daemon.plugin.sdk.** { *; }
-keep interface io.github.lengsukq.opaldesk.daemon.plugin.sdk.** { *; }
# The preview implementation is reached exclusively through Class.forName.
-keep,allowoptimization class io.github.lengsukq.opaldesk.extensions.ipv6.DdnsProviderImpl {
    public <init>();
}
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepattributes LineNumberTable,SourceFile
# Sentry ships consumer rules for its own reflection and JNI entry points.
# Keep stack trace locations above for retracing and diagnostic reports.
# Dependency consumer rules handle known optional integrations; do not hide
# missing application classes, Android platform references, or SDK regressions.
