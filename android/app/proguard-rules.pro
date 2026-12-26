# ML Kit finds these by name and calls their constructors, which full-mode shrinking removes.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
