# Push shells only (flavour "fcm"). Firebase ships its own consumer keep rules; these lines only cover classes
# left out on purpose in build.gradle.kts (the delivery-metrics uploader).

# firebase-messaging's optional datatransport API carries a compile-time-only AutoValue annotation that R8
# reports as missing; nothing reads it at run time. (AppMint: -dontwarn com.google.auto.value.**)
-dontwarn com.google.auto.value.AutoValue$CopyAnnotations
