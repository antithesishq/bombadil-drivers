# R8 rules for the UID 2000 app_process IActivityController daemon.
# app_process invokes ControllerMain.main(String[]) directly by name.
-keep class me.uzaaft.bombadil.controller.ControllerMain {
    public static void main(java.lang.String[]);
    private static volatile android.os.IBinder activeBinder;
    private static volatile java.lang.Object activeProxy;
}
# Readable stack traces in stderr; the dex is tiny either way.
-dontobfuscate
