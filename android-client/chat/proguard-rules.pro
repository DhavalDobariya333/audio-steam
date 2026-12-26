# Keep OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# Keep Coroutines
-dontwarn kotlinx.coroutines.**
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Keep Gson models & annotations
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class com.audiostream.chat.ChatMessage { *; }
-keep class com.audiostream.chat.ConversationSummary { *; }
-keep class com.audiostream.chat.PendingOutboxItem { *; }

# Keep WebRTC JNI classes & reflection targets
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Keep Android components
-keep public class com.audiostream.chat.ChatApp extends android.app.Application
-keep public class com.audiostream.chat.ChatKeepAliveService extends android.app.Service
-keep public class com.audiostream.chat.CallForegroundService extends android.app.Service
-keep public class com.audiostream.chat.ChatReplyReceiver extends android.content.BroadcastReceiver
-keep public class com.audiostream.chat.CallActionReceiver extends android.content.BroadcastReceiver
-keep public class com.audiostream.chat.BootReceiver extends android.content.BroadcastReceiver
-keep public class com.audiostream.chat.AuthActivity extends androidx.appcompat.app.AppCompatActivity
-keep public class com.audiostream.chat.LockActivity extends androidx.appcompat.app.AppCompatActivity
-keep public class com.audiostream.chat.ConversationsActivity extends androidx.appcompat.app.AppCompatActivity
-keep public class com.audiostream.chat.ChatActivity extends androidx.appcompat.app.AppCompatActivity
-keep public class com.audiostream.chat.CallActivity extends androidx.appcompat.app.AppCompatActivity

-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable
