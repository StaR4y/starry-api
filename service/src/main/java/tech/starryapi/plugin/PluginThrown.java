package tech.starryapi.plugin;

/**
 * What came out of a plugin's code, as the host carries it on. It can be of any class, also of one that means something to the host
 * (an {@link tech.starryapi.common.ApiException} tells the caller a status, a code and a text), so it is kept apart from what the
 * host itself throws: of a plugin's exception the caller learns the class, and the runtime log that and the stack frames.
 */
final class PluginThrown extends RuntimeException {
    PluginThrown(Throwable thrown) { super(null, thrown, false, false); }

    /** The plugin's exception when {@code failure} carries one, and otherwise {@code failure}. */
    static Throwable unwrap(Throwable failure) {
        return failure instanceof PluginThrown ? failure.getCause() : failure;
    }

    /** The short name of the class of a failure, also of an anonymous one, which has none of its own. */
    static String nameOf(Throwable failure) {
        Class<?> type = unwrap(failure).getClass();
        return type.getSimpleName().isEmpty() ? type.getName().substring(type.getName().lastIndexOf('.') + 1) : type.getSimpleName();
    }
}
