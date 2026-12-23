# R8 keep rules for the app's release builds. Libraries ship their own consumer rules;
# this file covers what the app and its unpackaged or rule-less dependencies need.

# Keep line numbers so crash reports and the app's log lines retrace with the build's mapping.txt.
-keepattributes SourceFile,LineNumberTable

# Exception class names show in logs and in the support details of a failed payment.
-keepnames class * extends java.lang.Throwable

# Compose Navigation finds an enum route argument's class by its name (Class.forName).
-keepnames enum to.bitkit.**

# Event and sheet variants the app names in its logs by their class.
-keepnames class breez_sdk_spark.SdkEvent, breez_sdk_spark.SdkEvent$*
-keepnames class com.synonym.bitkitcore.WatcherEvent, com.synonym.bitkitcore.WatcherEvent$*
-keepnames class to.bitkit.ui.components.Sheet, to.bitkit.ui.components.Sheet$*

# btleplug (droidplug) Android Bluetooth support.
# These classes are loaded via JNI from Rust code; the local AAR ships no consumer rules.
-keep class com.nonpolynomial.btleplug.** { *; }

# jni-utils support library for btleplug; the local JAR ships no consumer rules.
-keep class io.github.gedgygedgy.rust.** { *; }

# Crypto puts the app's BouncyCastle provider first; it loads its service classes by name
# (KeyStore.BKS among them), all under these packages.
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }

# Breez Spark SDK UniFFI bindings over JNA. Its AAR ships no consumer rules
# (the same rules as the watch app's, see wear/proguard-rules.pro).
-keepclassmembers class breez_sdk_spark.** extends com.sun.jna.Structure {
    <fields>;
    <init>(...);
}
-keepclassmembers class breez_sdk_spark.** implements com.sun.jna.Callback {
    <methods>;
}
-keepclasseswithmembers,includedescriptorclasses class breez_sdk_spark.** {
    native <methods>;
}
-keepattributes RuntimeVisibleAnnotations
-keep,allowshrinking,allowoptimization class com.sun.jna.Structure$FieldOrder
-keep,allowshrinking,allowoptimization,allowobfuscation @com.sun.jna.Structure$FieldOrder class breez_sdk_spark.** {
    <fields>;
    <init>(...);
}

# kotlinx-datetime 0.9 uses this class only in TimeZone.toString(), and it is not in the public Android SDK.
# Do not print a kotlinx TimeZone; use its id.
-dontwarn java.time.zone.ZoneRulesProvider
