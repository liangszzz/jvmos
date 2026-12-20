package jkern.api;

/** An application loaded by the Java kernel into its own module layer. */
public interface App {
    /** Called once; the app keeps the capabilities it was given and nothing else. */
    void start(Caps caps) throws Exception;
}
