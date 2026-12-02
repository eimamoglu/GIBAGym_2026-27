# Persisted JSON is a versioned disk format. Keep reflective model fields stable under R8.
# Rules in META-INF/proguard are consumed automatically from this library JAR by R8.
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class at.gibagym.core.** { *; }
