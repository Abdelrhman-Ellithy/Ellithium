package Ellithium.core.execution.Internal.Loader;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class AgentSkillTest {
    /** What the build puts into the JAR. */
    private static final Path BUILT_SKILL = Path.of("target", "classes", "skills", "ellithium");
    private static final String CLAUDE = ".claude/skills/ellithium";
    private static final String AGENTS = ".agents/skills/ellithium";

    private Path folder;
    private Path project;

    @BeforeMethod
    public void createFolders() throws IOException {
        folder = Files.createTempDirectory("agent-skill");
        project = Files.createDirectory(folder.resolve("project"));
    }

    @AfterMethod(alwaysRun = true)
    public void deleteFolders() throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            files.sorted((a, b) -> b.compareTo(a)).map(Path::toFile).forEach(File::delete);
        }
    }

    @Test
    public void theBuildPacksTheSkillOfTheRepository() throws IOException {
        Map<String, String> source = filesIn(Path.of("skills", "ellithium"));
        assertTrue(source.containsKey("SKILL.md"));
        assertEquals(filesIn(BUILT_SKILL), source);
    }

    @Test
    public void aProjectWithoutTheSkillGetsItInBothFolders() throws IOException {
        StartUpLoader.addAgentSkill(jar(true), project.toFile());

        Map<String, String> expected = filesIn(BUILT_SKILL);
        assertEquals(filesIn(project.resolve(CLAUDE)), expected);
        assertEquals(filesIn(project.resolve(AGENTS)), expected);
    }

    @Test
    public void anEditedCopyAndOtherSkillsStayAsTheyAre() throws IOException {
        Path edited = write(project.resolve(CLAUDE).resolve("SKILL.md"), "my own text");
        Path other = write(project.resolve(".claude/skills/other/SKILL.md"), "another skill");

        StartUpLoader.addAgentSkill(jar(true), project.toFile());

        assertEquals(filesIn(project.resolve(CLAUDE)), Map.of("SKILL.md", "my own text"), edited.toString());
        assertEquals(Files.readString(other), "another skill");
        assertEquals(filesIn(project.resolve(AGENTS)), filesIn(BUILT_SKILL));
    }

    @Test
    public void aSecondRunChangesNothing() throws IOException {
        StartUpLoader.addAgentSkill(jar(true), project.toFile());
        Files.delete(project.resolve(AGENTS).resolve("references/api.md"));
        Map<String, String> before = filesIn(project);

        StartUpLoader.addAgentSkill(jar(true), project.toFile());

        assertEquals(filesIn(project), before);
    }

    @Test
    public void aJarWithoutTheSkillLeavesNoEmptyFolder() throws IOException {
        StartUpLoader.addAgentSkill(jar(false), project.toFile());
        StartUpLoader.addAgentSkill(null, project.toFile());
        StartUpLoader.addAgentSkill(folder.resolve("missing.jar").toFile(), project.toFile());

        assertEquals(project.toFile().list(), new String[0]);
    }

    @Test
    public void theSettingTurnsItOff() throws IOException {
        assertFalse(StartUpLoader.agentSkillEnabled(settings("off.properties", "ellithium.agentSkill.enabled=false")));
        assertTrue(StartUpLoader.agentSkillEnabled(settings("on.properties", "ellithium.agentSkill.enabled=true")));
        assertTrue(StartUpLoader.agentSkillEnabled(settings("old.properties", "retryCountOnFailure=0")));
    }

    private String settings(String name, String line) throws IOException {
        return write(folder.resolve(name), line).toString();
    }

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private File jar(boolean withSkill) throws IOException {
        Path jar = folder.resolve(withSkill ? "with-skill.jar" : "without-skill.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            // Maven also writes an entry for every folder
            for (String entry : withSkill ? new String[]{"skills/", "skills/ellithium/", "skills/ellithium/references/"} : new String[]{"skills/"}) {
                out.putNextEntry(new JarEntry(entry));
                out.closeEntry();
            }
            put(out, "properties/config.properties", "retryCountOnFailure=0");
            put(out, "skills/ellithium-other/SKILL.md", "a neighbour with a similar name");
            if (withSkill) {
                for (Map.Entry<String, String> file : filesIn(BUILT_SKILL).entrySet()) {
                    put(out, "skills/ellithium/" + file.getKey(), file.getValue());
                }
            }
        }
        return jar.toFile();
    }

    private static void put(JarOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static Map<String, String> filesIn(Path root) throws IOException {
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                found.put(root.relativize(file).toString().replace('\\', '/'), Files.readString(file));
            }
        }
        return found;
    }
}
