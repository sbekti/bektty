package android.util;

/** Logs to the test's output, in place of the Android stub, which throws off a device. */
public final class Log {
    private Log() {}

    public static int i(String tag, String message) {
        return print("I", tag, message);
    }

    public static int w(String tag, String message) {
        return print("W", tag, message);
    }

    public static int e(String tag, String message) {
        return print("E", tag, message);
    }

    private static int print(String level, String tag, String message) {
        System.out.println(level + "/" + tag + ": " + message);
        return 0;
    }
}
