import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/** One-step build and run, identical on Windows, macOS and Linux: java Build.java [run|test|sim|smoke|jar] */
public class Build {
    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "run" : args[0];
        String[] rest = args.length < 2 ? new String[0] : Arrays.copyOfRange(args, 1, args.length);
        if (ToolProvider.getSystemJavaCompiler() == null || Runtime.version().feature() < 17) {
            System.err.println("A JDK 17 or newer is required (a JRE is not enough).");
            System.exit(1);
        }
        // The compiler API does not expand "lib/*", so list the jars.
        String[] jars = new File("lib").list((dir, name) -> name.endsWith(".jar"));
        Arrays.sort(jars);
        String lib = String.join(File.pathSeparator, Arrays.stream(jars).map(j -> "lib" + File.separator + j).toList());
        delete(Path.of("out"));
        compile("src/main/java", "out/main", lib);
        copyTree(Path.of("src/main/resources"), Path.of("out/main"));
        String classpath = "out/main" + File.pathSeparator + lib;
        switch (command) {
            case "run" -> exec(Map.of("EVAL_ENABLED", "true", "ADMIN_PASSWORD", "admin12345"), "-cp", classpath, "tomato.App");
            case "test" -> {
                compile("src/test/java", "out/test", classpath + File.pathSeparator + "lib/test/junit-platform-console-standalone.jar");
                exec(Map.of(), "-jar", "lib/test/junit-platform-console-standalone.jar", "-cp",
                        "out/test" + File.pathSeparator + classpath, "--scan-class-path", "out/test", "--disable-banner", "--fail-if-no-tests");
            }
            case "sim", "smoke" -> {
                String source = command.equals("sim") ? "scripts/Simulator.java" : "scripts/Smoke.java";
                List<String> a = new ArrayList<>(List.of("-cp", lib, source));
                a.addAll(List.of(rest));
                exec(Map.of(), a.toArray(String[]::new));
            }
            case "compile" -> System.out.println("Compiled to out/main");
            default -> System.err.println("Unknown command: " + command);
        }
    }

    private static void compile(String sources, String target, String classpath) throws Exception {
        Files.createDirectories(Path.of(target));
        List<String> a = new ArrayList<>(List.of("--release", "17", "-nowarn", "-Xlint:-path", "-encoding", "UTF-8", "-cp", classpath, "-d", target));
        try (Stream<Path> files = Files.walk(Path.of(sources))) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(p -> a.add(p.toString()));
        }
        int code = ToolProvider.getSystemJavaCompiler().run(null, null, null, a.toArray(String[]::new));
        if (code != 0) System.exit(code);
    }

    private static void exec(Map<String, String> defaults, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
        defaults.forEach(pb.environment()::putIfAbsent);
        Process p = pb.start();
        Runtime.getRuntime().addShutdownHook(new Thread(p::destroy));
        System.exit(p.waitFor());
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void delete(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (Stream<Path> files = Files.walk(root)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }
}
