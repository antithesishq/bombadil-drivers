# R8 rules for Bombadil's Tier 1 JVMTI helper DEX.
# libbombadil_jvmti.so loads JvmtiHelper via DexClassLoader, binds native
# coverage entry points via RegisterNatives, and invokes start(...).
-keep class me.uzaaft.bombadil.jvmti.JvmtiHelper {
    public static void start(java.lang.String);
    public static void start(java.lang.String, java.lang.String);
    public static native int[] nativeDrainCoverage();
    public static native int nativeArmedMethodCount();
}
-dontobfuscate
