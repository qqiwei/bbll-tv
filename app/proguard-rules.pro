# 所有请求/响应模型都用 Gson 反射，保留字段名
-keep class com.bbll.tv.model.** { *; }
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn okhttp3.**
-dontwarn okio.**
