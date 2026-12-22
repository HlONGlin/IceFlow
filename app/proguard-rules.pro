# gomobile 生成的 mihomo 绑定
-keep class libmihomo.** { *; }
-keep class go.** { *; }

# Rust JNI 入口与反向回调
-keep class com.iceflow.core.IceCoreBridge { *; }
-keep class com.iceflow.service.AndroidUidResolver {
    public java.lang.String resolveOwner(boolean, java.lang.String, int, java.lang.String, int);
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class com.iceflow.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
