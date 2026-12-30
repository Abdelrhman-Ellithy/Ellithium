package Ellithium.config;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/** Checks README.md, AGENTS.md and the skill for AI coding agents against the code they describe. */
public class DocumentationTest {
    private static final Path CLASSES = Path.of("target", "classes");
    private static final Pattern JAVA_BLOCK = Pattern.compile("```java\\R(.*?)```", Pattern.DOTALL);
    private static final Pattern ANY_BLOCK = Pattern.compile("```.*?```", Pattern.DOTALL);
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`\\n]+)`");
    /** Calls in the text that belong to Java or Selenium, mostly as something to avoid. */
    private static final Set<String> NOT_ELLITHIUM = Set.of("quit", "cssSelector", "getShadowRoot", "soft");

    @DataProvider
    public Object[][] documents() throws IOException {
        try (Stream<Path> skill = Files.walk(Path.of("skills"))) {
            return Stream.concat(Stream.of(Path.of("README.md"), Path.of("AGENTS.md")),
                            skill.filter(file -> file.toString().endsWith(".md")))
                    .map(file -> new Object[]{file}).toArray(Object[][]::new);
        }
    }

    @Test(dataProvider = "documents")
    public void completeJavaExamplesCompile(Path document) throws IOException {
        Path folder = Files.createTempDirectory("doc-examples");
        try {
            List<Path> sources = new ArrayList<>(completeClasses(document, folder));
            if (sources.isEmpty()) return;
            Path skill = Path.of("skills", "ellithium", "SKILL.md");
            if (document.startsWith("skills") && !document.equals(skill)) sources.addAll(completeClasses(skill, folder));

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            DiagnosticCollector<JavaFileObject> messages = new DiagnosticCollector<>();
            try (StandardJavaFileManager files = compiler.getStandardFileManager(messages, null, null)) {
                String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
                compiler.getTask(null, files, messages, List.of("-proc:none", "-cp", classPath, "-d", folder.toString()),
                        null, files.getJavaFileObjectsFromPaths(sources)).call();
            }
            List<String> errors = messages.getDiagnostics().stream()
                    .filter(message -> message.getKind() == Diagnostic.Kind.ERROR)
                    .map(message -> message.getMessage(Locale.ENGLISH)).toList();
            assertEquals(errors, List.of(), document + " has an example that does not compile");
        } finally {
            delete(folder);
        }
    }

    @Test(dataProvider = "documents")
    public void namedMethodsExistWithThatManyValues(Path document) throws IOException {
        Map<String, Set<Integer>> library = libraryMethods();
        Set<String> wrong = new TreeSet<>();
        for (String code : inlineCode(document)) {
            Matcher call = Pattern.compile("(?:^|\\.)([a-z]\\w*)\\(([^()]*)\\)").matcher(code);
            while (call.find()) {
                String name = call.group(1);
                if (NOT_ELLITHIUM.contains(name)) continue;
                Set<Integer> counts = library.get(name);
                String values = call.group(2).trim();
                boolean open = values.isEmpty() || values.contains("...") || values.contains("\u2026");
                if (counts == null || !open && !counts.contains(values.split(",").length)) wrong.add(code);
            }
        }
        assertEquals(String.join(", ", wrong), "", document + " names methods that Ellithium does not have");
    }

    @Test(dataProvider = "documents")
    public void namedEnumValuesAndClassesExist(Path document) throws IOException {
        String text = Files.readString(document);
        Set<String> wrong = new TreeSet<>();
        for (Class<?> type : libraryClasses()) {
            if (!type.isEnum()) continue;
            Set<String> values = Arrays.stream(type.getEnumConstants()).map(value -> ((Enum<?>) value).name()).collect(Collectors.toSet());
            Matcher use = Pattern.compile("\\b" + type.getSimpleName() + "\\.([A-Z]\\w*)((?: \\| [A-Z]\\w*)*)").matcher(text);
            while (use.find()) {
                Stream.concat(Stream.of(use.group(1)), Stream.of(use.group(2).split(" \\| ")).filter(value -> !value.isEmpty()))
                        .filter(value -> !values.contains(value)).forEach(value -> wrong.add(type.getSimpleName() + "." + value));
            }
        }
        Matcher name = Pattern.compile("\\bEllithium(?:\\.\\w+)+\\.[A-Z]\\w*").matcher(text);
        while (name.find()) {
            String path = name.group().replace('.', '/');
            if (!Files.exists(CLASSES.resolve(path + ".class")) && !Files.isDirectory(CLASSES.resolve(path))) wrong.add(name.group());
        }
        assertEquals(String.join(", ", wrong), "", document + " names classes or values that do not exist");
    }

    @Test(dataProvider = "documents")
    public void settingsExistWithTheirRealDefault(Path document) throws IOException {
        Properties settings = settings();
        Set<String> families = settings.stringPropertyNames().stream()
                .map(key -> key.replaceFirst("\\..*", ".")).filter(key -> key.endsWith(".")).collect(Collectors.toSet());
        Set<String> wrong = new TreeSet<>();
        for (String code : inlineCode(document)) {
            String key = code.replaceFirst("=.*", "").trim();
            boolean looksLikeSetting = key.matches("[a-z]\\w*(\\.\\w+)+") && families.contains(key.replaceFirst("\\..*", "."))
                    && !key.endsWith(".properties") && !key.endsWith(".md");
            if (looksLikeSetting && !settings.containsKey(key)) wrong.add(key);
        }
        Matcher row = Pattern.compile("^\\| *`([\\w.]+)` *\\| *`([^`]*)` *\\|", Pattern.MULTILINE).matcher(Files.readString(document));
        while (row.find()) {
            String real = settings.getProperty(row.group(1));
            if (real != null && !real.trim().equals(row.group(2))) wrong.add(row.group(1) + " is " + real + ", not " + row.group(2));
        }
        Matcher block = Pattern.compile("```properties\\R(.*?)```", Pattern.DOTALL).matcher(Files.readString(document));
        while (block.find()) {
            Properties example = new Properties();
            example.load(new StringReader(block.group(1)));
            for (String key : example.stringPropertyNames()) {
                if (!settings.containsKey(key)) wrong.add(key);
                // a comment behind a value becomes part of the value
                if (example.getProperty(key).contains(" #")) wrong.add(key + "=" + example.getProperty(key));
            }
        }
        assertEquals(String.join(", ", wrong), "", document + " describes settings wrongly");
    }

    @Test(dataProvider = "documents")
    public void localLinksLeadToAFile(Path document) throws IOException {
        Set<String> broken = new TreeSet<>();
        Matcher link = Pattern.compile("(?:\\]\\(|(?:href|src)=\")([^)\"#\\s]+)(?:#[^)\"\\s]*)?[)\"]").matcher(Files.readString(document));
        while (link.find()) {
            String target = link.group(1);
            Path parent = document.getParent() == null ? Path.of("") : document.getParent();
            if (!target.matches("\\w+:.*") && !Files.exists(parent.resolve(target))) broken.add(target);
        }
        assertEquals(String.join(", ", broken), "", document + " has links that lead nowhere");
    }

    @Test(dataProvider = "documents")
    public void thereAreNoEmojis(Path document) throws IOException {
        String text = Files.readString(document);
        String emojis = text.codePoints().filter(c -> Character.isEmoji(c) && c > 0xFF || c == 0xFE0F)
                .mapToObj(Character::toString).distinct().collect(Collectors.joining(" "));
        assertEquals(emojis, "", document + " has emojis");
    }

    @Test(dataProvider = "documents")
    public void theSetupUsesThisVersion(Path document) throws IOException {
        Matcher version = Pattern.compile("<(?:ellithium\\.version|Ellithiumversion)>([^<]+)<").matcher(Files.readString(document));
        while (version.find()) assertEquals(version.group(1), projectVersion(), document + " shows another version");
    }

    @Test
    public void theSkillFollowsTheCommonRules() throws IOException {
        String text = Files.readString(Path.of("skills", "ellithium", "SKILL.md"));
        Matcher head = Pattern.compile("\\A---\\Rname: (\\S+)\\Rdescription: (.+)\\R---\\R").matcher(text);
        assertTrue(head.find(), "SKILL.md starts with its name and description");
        assertEquals(head.group(1), "ellithium", "the name is the folder's name");
        assertTrue(head.group(2).length() <= 1024, "the description has at most 1024 characters");
        assertTrue(text.lines().count() < 500, "the main file stays short");
    }

    private static List<Path> completeClasses(Path document, Path folder) throws IOException {
        List<Path> sources = new ArrayList<>();
        Matcher block = JAVA_BLOCK.matcher(Files.readString(document));
        while (block.find()) {
            String code = block.group(1);
            Matcher type = Pattern.compile("^public class (\\w+)", Pattern.MULTILINE).matcher(code);
            if (!code.contains("import ") || !type.find()) continue;
            Matcher pack = Pattern.compile("^package ([\\w.]+);", Pattern.MULTILINE).matcher(code);
            Path source = folder.resolve(pack.find() ? pack.group(1).replace('.', '/') : ".").resolve(type.group(1) + ".java").normalize();
            Files.createDirectories(source.getParent());
            sources.add(Files.writeString(source, code));
        }
        return sources;
    }

    private static List<String> inlineCode(Path document) throws IOException {
        Matcher code = INLINE_CODE.matcher(ANY_BLOCK.matcher(Files.readString(document)).replaceAll(""));
        return code.results().map(result -> result.group(1)).toList();
    }

    private static Map<String, Set<Integer>> libraryMethods() throws IOException {
        Map<String, Set<Integer>> found = new HashMap<>();
        for (Class<?> type : libraryClasses()) {
            for (Method method : type.getMethods()) {
                if (method.getDeclaringClass() != Object.class) {
                    found.computeIfAbsent(method.getName(), name -> new TreeSet<>()).add(method.getParameterCount());
                }
            }
        }
        return found;
    }

    private static List<Class<?>> libraryClasses() throws IOException {
        List<Class<?>> found = new ArrayList<>();
        for (String folder : List.of("Ellithium/core/driver", "Ellithium/core/DB", "Ellithium/core/API", "Ellithium/Utilities")) {
            try (Stream<Path> files = Files.walk(CLASSES.resolve(folder))) {
                for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                    String name = CLASSES.relativize(file).toString().replace('\\', '/').replace('/', '.').replaceFirst("\\.class$", "");
                    try {
                        Class<?> type = Class.forName(name, false, DocumentationTest.class.getClassLoader());
                        type.getMethods();
                        found.add(type);
                    } catch (ClassNotFoundException | LinkageError e) {
                        throw new AssertionError("Cannot read " + name, e);
                    }
                }
            }
        }
        return found;
    }

    private static Properties settings() throws IOException {
        Properties settings = new Properties();
        try (Stream<Path> files = Files.list(Path.of("src", "main", "resources", "properties"))) {
            for (Path file : files.toList()) {
                for (String line : Files.readAllLines(file)) {
                    Matcher setting = Pattern.compile("^#? ?([\\w.]+)=(.*)$").matcher(line.trim());
                    if (setting.matches()) {
                        if (line.startsWith("#")) settings.putIfAbsent(setting.group(1), setting.group(2));
                        else settings.put(setting.group(1), setting.group(2));
                    }
                }
            }
        }
        return settings;
    }

    private static String projectVersion() throws IOException {
        Matcher version = Pattern.compile("<artifactId>ellithium</artifactId>\\s*<version>([^<]+)<").matcher(Files.readString(Path.of("pom.xml")));
        assertTrue(version.find(), "pom.xml has a version");
        return version.group(1);
    }

    private static void delete(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.sorted((a, b) -> b.compareTo(a)).toList()) Files.delete(file);
        }
    }
}
