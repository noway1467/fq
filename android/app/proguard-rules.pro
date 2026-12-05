# Shizuku 在独立进程按类名与 Context 构造器加载；反射读取系统 API 不需要修改应用隐藏 API 策略。
-keep class org.feiqlight.android.ClipboardUserService { public <init>(android.content.Context); }
-keep class org.feiqlight.android.BackgroundAssistUserService { public <init>(android.content.Context); }
