package ru.ozon.uitp.e2e;

/** Заглушка Activator для оффлайн-компиляции javac. */
public final class Activator {
    private Activator() {
    }

    public static String getVanessaTestsPath() {
        return null;
    }

    public static void logError(String message, Throwable t) {
        System.err.println(message);
        if (t != null) {
            t.printStackTrace();
        }
    }

    public static void logError(String message) {
        System.err.println(message);
    }
}
