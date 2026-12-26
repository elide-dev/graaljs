import org.graalvm.polyglot.Context;

/** Regression for elide-dev/graaljs#43. Run on the release JVM with its matching language JARs. */
public final class ConsecutiveAwait {
    public static void main(String[] args) {
        try (var context = Context.newBuilder("js")
                        .allowExperimentalOptions(true)
                        .option("js.bci", "true")
                        .option("engine.BackgroundCompilation", "false")
                        .option("engine.CompilationFailureAction", "ExitVM")
                        .build()) {
            context.eval("js", """
                            async function run() {
                              for (let i = 0; i < 16384; i++) {
                                const result = await i;
                                if (result !== i || (await i) !== i) throw Error("bad resume");
                              }
                              globalThis.completed = true;
                            }
                            run();
                            """);
            if (!context.eval("js", "globalThis.completed === true").asBoolean()) {
                throw new AssertionError("The async loop did not complete");
            }
        }
    }
}
