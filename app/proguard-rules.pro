# DriveVault release hardening & privacy rules
# Strip debug/verbose/info logs from transitive libraries in release builds so filenames
# or hardware details are never leaked to Android logcat.
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
