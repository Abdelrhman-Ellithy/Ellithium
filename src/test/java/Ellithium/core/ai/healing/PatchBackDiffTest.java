package Ellithium.core.ai.healing;

import Ellithium.core.ai.JavaSourceModifier;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Patch-back: a patch keeps every untouched character of the user's file, and a proposal is a unified diff of exactly that change,
 * which {@code git apply} accepts.
 */
public class PatchBackDiffTest {

    private static final String PAGE = """
            package pages;

            import org.openqa.selenium.By;

            public class LoginPage   {
                // hand-aligned fields, odd spacing and comments must survive a patch
                private final By  user   = By.id("user");
                private final By password = By.id(  "pwd" );

                public void login(Driver d) {
                    d.click(By.id("old-login"));      // inline locator
                }
            }
            """;

    private static Path pageFile(String content) throws Exception {
        Path dir = Files.createTempDirectory("ell-patch");
        Path f = dir.resolve("LoginPage.java");
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return f;
    }

    @Test
    public void fieldPatchChangesOnlyTheInitializer() throws Exception {
        Path f = pageFile(PAGE);
        String after = JavaSourceModifier.previewPatch(f.toString(), "password", null, null, "By.cssSelector(\"#password\")");
        Assert.assertNotNull(after);
        List<String> a = PAGE.lines().toList(), b = after.lines().toList();
        Assert.assertEquals(b.size(), a.size(), "no line added or removed");
        int changed = 0;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equals(b.get(i))) {
                changed++;
                Assert.assertTrue(b.get(i).contains("By.cssSelector(\"#password\")"), b.get(i));
            }
        }
        Assert.assertEquals(changed, 1, "only the patched line differs:\n" + after);
        Assert.assertEquals(Files.readString(f), PAGE, "a preview writes nothing");
    }

    @Test
    public void inlinePatchKeepsTheTrailingComment() throws Exception {
        Path f = pageFile(PAGE);
        String after = JavaSourceModifier.previewPatch(f.toString(), null, "id", "old-login", "By.id(\"login\")");
        Assert.assertNotNull(after);
        Assert.assertTrue(after.contains("d.click(By.id(\"login\"));      // inline locator"), after);
        Assert.assertTrue(after.contains("private final By  user   = By.id(\"user\");"), "untouched lines keep their spacing");
    }

    @Test
    public void proposalDiffAppliesWithGit() throws Exception {
        for (String eol : new String[]{"\n", "\r\n"}) {
            String content = PAGE.replace("\n", eol);
            Path f = pageFile(content);
            Path dir = f.getParent();
            String after = JavaSourceModifier.previewPatch(f.toString(), "password", null, null, "By.cssSelector(\"#password\")");
            String diff = SourcePatchQueue.unifiedDiff("LoginPage.java", content, after);
            Path patch = dir.resolve("p.patch");
            Files.writeString(patch, diff, StandardCharsets.UTF_8);
            if (!run(dir, "git", "init", "-q")) throw new SkipException("git is not available");
            run(dir, "git", "config", "core.autocrlf", "false");
            Assert.assertTrue(run(dir, "git", "apply", "--check", "p.patch"), "git apply --check rejected:\n" + diff);
            Assert.assertTrue(run(dir, "git", "apply", "p.patch"));
            Assert.assertEquals(Files.readString(f), after, "applying the proposal yields the patched file (eol " + eol.length() + ")");
        }
    }

    @Test
    public void diffOfAFileWithoutFinalNewlineApplies() throws Exception {
        String content = PAGE.stripTrailing();
        Path f = pageFile(content);
        Path dir = f.getParent();
        String after = content.replace("By.id(\"old-login\")", "By.id(\"login\")");
        Files.writeString(dir.resolve("p.patch"), SourcePatchQueue.unifiedDiff("LoginPage.java", content, after), StandardCharsets.UTF_8);
        if (!run(dir, "git", "init", "-q")) throw new SkipException("git is not available");
        run(dir, "git", "config", "core.autocrlf", "false");   // compare bytes as written, not as Windows git would convert them
        Assert.assertTrue(run(dir, "git", "apply", "p.patch"));
        Assert.assertEquals(Files.readString(f), after);
    }

    private static boolean run(Path dir, String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
