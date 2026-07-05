# GrindMate — add rules when enabling minify

# sherpa-onnx: classes are constructed/called from JNI by name — must not be
# renamed or stripped, or on-device TTS crashes in release builds.
-keep class com.k2fsa.sherpa.onnx.** { *; }

# TTS audio callback: sherpa's native C++ resolves the streaming callback by its TYPED
# signature invoke([F)Ljava/lang/Integer; (see SherpaTtsClient.speak). In release, R8 can
# strip/rename that bridge method because nothing in Kotlin/Java calls it — only JNI does,
# by name — which reintroduces the NoSuchMethodError/native abort the code comment warns
# about. Keep the whole speech package and the typed invoke() bridges so it survives minify.
-keep class com.venom.grindmate.speech.** { *; }
# Belt-and-suspenders: the audio callback is an anonymous Function1<FloatArray, Int>.
# Native code resolves its TYPED bridge invoke([F)Ljava/lang/Integer; by signature, so
# keep every invoke() overload on ANY Function1 implementor from being renamed/removed.
-keepclassmembers class * implements kotlin.jvm.functions.Function1 {
    *** invoke(...);
}

# Custom views inflated from XML by their fully-qualified name need their (Context, AttributeSet)
# constructor kept or layout inflation throws at runtime. AGP usually generates this rule from
# the layout reference automatically, but keep it explicitly to be safe (BackAwareEditText is on
# the overlay's typing path — if it were stripped, the chat box would crash the overlay).
-keep class com.venom.grindmate.overlay.BackAwareEditText {
    public <init>(android.content.Context, android.util.AttributeSet);
}

# MainActivity widens the nav-drawer swipe zone by reflecting on these private fields.
# Keep them so the reflection keeps working in minified release builds (it degrades
# gracefully if missing, but this preserves the wider swipe area).
-keepclassmembers class androidx.drawerlayout.widget.DrawerLayout {
    androidx.customview.widget.ViewDragHelper mLeftDragger;
    androidx.customview.widget.ViewDragHelper mRightDragger;
}
-keepclassmembers class androidx.customview.widget.ViewDragHelper {
    int mEdgeSize;
}

# EncryptedSharedPreferences (androidx.security-crypto) is backed by Google Tink, which uses
# reflection + protobuf internally. Tink ships its own consumer rules, but keep its classes
# and silence warnings as belt-and-suspenders so R8 can't break crypto init at runtime
# (which would otherwise throw when opening the encrypted profile store).
-keep class com.google.crypto.tink.** { *; }
-keep class androidx.security.crypto.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
