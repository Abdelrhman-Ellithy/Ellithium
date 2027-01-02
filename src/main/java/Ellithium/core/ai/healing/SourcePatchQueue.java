package Ellithium.core.ai.healing;

import Ellithium.core.ai.JavaSourceModifier;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

class SourcePatchQueue {

    private final ConcurrentLinkedQueue<AISelfHealer.SourcePatch> queue;

    SourcePatchQueue(ConcurrentLinkedQueue<AISelfHealer.SourcePatch> queue) {
        this.queue = queue;
    }

    void queue(AISelfHealer.SourcePatch patch) {
        queue.add(patch);
    }

    Map<String, AISelfHealer.SourcePatch> resolvePatchConflicts(Iterable<AISelfHealer.SourcePatch> patches) {
        LinkedHashMap<String, AISelfHealer.SourcePatch> uniquePatches = new LinkedHashMap<>();
        for (AISelfHealer.SourcePatch patch : patches) {
            String key = (patch.filePath != null ? patch.filePath : "") + "|"
                    + (patch.fieldName != null ? patch.fieldName : "") + "|"
                    + (patch.byMethod != null ? patch.byMethod : "") + "|"
                    + (patch.byValue != null ? patch.byValue : "");
            AISelfHealer.SourcePatch existing = uniquePatches.get(key);
            if (existing == null || patch.confidence > existing.confidence) {
                uniquePatches.put(key, patch);
            }
        }
        return uniquePatches;
    }

    private final Map<String, AISelfHealer.SourcePatch> cumulativeProposals = new LinkedHashMap<>();

    synchronized void clearProposals() {
        cumulativeProposals.clear();
    }

    synchronized void apply() {
        if (queue.isEmpty()) return;
        // drain with poll(): a patch queued by another thread while this one runs stays queued for the next apply
        // (iterating and then clear() dropped any patch added in between)
        java.util.List<AISelfHealer.SourcePatch> drained = new java.util.ArrayList<>();
        for (AISelfHealer.SourcePatch p; (p = queue.poll()) != null; ) drained.add(p);
        Map<String, AISelfHealer.SourcePatch> uniquePatches = resolvePatchConflicts(drained);

        double storeThreshold = AIConfigLoader.getHealingStoreThreshold();
        java.util.List<AISelfHealer.SourcePatch> qualified = new java.util.ArrayList<>();
        for (AISelfHealer.SourcePatch patch : uniquePatches.values()) {
            if (patch.confidence >= storeThreshold) qualified.add(patch);
        }
        if (qualified.isEmpty()) return;

        if (AIConfigLoader.isCI() || AIConfigLoader.isProposalMode()) {
            String modeStr = AIConfigLoader.isProposalMode() ? "PROPOSAL_ONLY" : "CI";
            Reporter.log("[SOURCE-PATCH] " + modeStr + " mode active — exporting " + qualified.size()
                    + " patch proposal(s) without modifying source files", LogLevel.INFO_YELLOW);
            for (AISelfHealer.SourcePatch p : qualified) {
                String key = (p.filePath != null ? p.filePath : "") + "|"
                        + (p.fieldName != null ? p.fieldName : "") + "|"
                        + (p.byMethod != null ? p.byMethod : "") + "|"
                        + (p.byValue != null ? p.byValue : "");
                cumulativeProposals.put(key, p);
            }
            exportProposals(cumulativeProposals.values());
            return;
        }

        Reporter.log("AI Self-Healing: Applying " + qualified.size() + " source patches...", LogLevel.INFO_YELLOW);
        int applied = 0;
        for (AISelfHealer.SourcePatch patch : qualified) {
            if (Ellithium.core.ai.HealingTelemetryStore.hasEffectMismatch(patch.brokenLocator)) {
                // the healed element's click did something else than the original element's: never write it into the source
                Reporter.log("AI Self-Healing: source patch held back for " + patch.brokenLocator
                        + " — the healed element's click behaved differently from the original (see the [SUSPICIOUS HEAL] warning)",
                        LogLevel.WARN);
                continue;
            }
            boolean written = false;
            if (patch.fieldName != null) {
                written = JavaSourceModifier.updateLocatorValue(patch.filePath, patch.fieldName, patch.newLocatorExpression);
            } else if (patch.byMethod != null) {
                written = JavaSourceModifier.updateLocatorByOldValue(patch.filePath, patch.byMethod, patch.byValue, patch.newLocatorExpression);
            }
            if (written) applied++;
        }
        Reporter.log("AI Self-Healing: " + applied + "/" + qualified.size() + " source patches applied", LogLevel.INFO_GREEN);
    }

    private void exportProposals(java.util.Collection<AISelfHealer.SourcePatch> patches) {
        if (patches == null || patches.isEmpty()) return;
        try {
            java.nio.file.Path proposalDir = java.nio.file.Paths.get(Ellithium.config.management.ConfigContext.getOutputFolder(), "healing-proposals");
            java.nio.file.Files.createDirectories(proposalDir);

            // 1. JSON manifest
            StringBuilder json = new StringBuilder("[\n");
            int count = 0;
            for (AISelfHealer.SourcePatch patch : patches) {
                if (count > 0) json.append(",\n");
                json.append("  {\n");
                json.append("    \"filePath\": \"").append(escapeJson(patch.filePath)).append("\",\n");
                json.append("    \"fieldName\": ").append(patch.fieldName != null ? "\"" + escapeJson(patch.fieldName) + "\"" : "null").append(",\n");
                json.append("    \"byMethod\": ").append(patch.byMethod != null ? "\"" + escapeJson(patch.byMethod) + "\"" : "null").append(",\n");
                json.append("    \"byValue\": ").append(patch.byValue != null ? "\"" + escapeJson(patch.byValue) + "\"" : "null").append(",\n");
                json.append("    \"newLocatorExpression\": \"").append(escapeJson(patch.newLocatorExpression)).append("\",\n");
                json.append("    \"confidence\": ").append(String.format(java.util.Locale.US, "%.3f", patch.confidence)).append(",\n");
                json.append("    \"tier\": ").append(patch.tier).append(",\n");
                json.append("    \"page\": ").append(patch.page != null ? "\"" + escapeJson(patch.page) + "\"" : "null").append(",\n");
                json.append("    \"clickEffect\": \"").append(effectVerdict(patch)).append("\"\n");
                json.append("  }");
                count++;
            }
            json.append("\n]\n");
            Ellithium.core.ai.internal.AtomicFiles.writeString(proposalDir.resolve("locator-patches.json"), json.toString());

            // 2. A unified diff of the real change (computed exactly as the patch would write it): `git apply` accepts it
            StringBuilder diff = new StringBuilder();
            int skipped = 0;
            for (AISelfHealer.SourcePatch patch : patches) {
                String after = Ellithium.core.ai.JavaSourceModifier.previewPatch(
                        patch.filePath, patch.fieldName, patch.byMethod, patch.byValue, patch.newLocatorExpression);
                String before = null;
                try { before = java.nio.file.Files.readString(java.nio.file.Paths.get(patch.filePath)); } catch (Exception ignored) {}
                if (after == null || before == null || after.equals(before)) { skipped++; continue; }
                diff.append(unifiedDiff(repoRelative(patch.filePath), before, after));
            }
            if (skipped > 0) {
                Reporter.log("[SOURCE-PATCH] " + skipped + " proposal(s) could not be rendered as a diff (locator not found in its file)"
                        + " — see locator-patches.json", LogLevel.INFO_YELLOW);
            }
            Ellithium.core.ai.internal.AtomicFiles.writeString(proposalDir.resolve("healing-locators.patch"), diff.toString());

            Reporter.log("[SOURCE-PATCH] Exported " + patches.size() + " proposal(s) to " + proposalDir, LogLevel.INFO_GREEN);
        } catch (Exception e) {
            Reporter.log("[SOURCE-PATCH] Failed to export healing proposals: " + e.getMessage(), LogLevel.WARN);
        }
    }

    /** "mismatch" when a used heal of this locator clicked differently from the original element, else "match / not checked". */
    private static String effectVerdict(AISelfHealer.SourcePatch patch) {
        return Ellithium.core.ai.HealingTelemetryStore.hasEffectMismatch(patch.brokenLocator) ? "mismatch" : "match or not checked";
    }

    /** {@code path} relative to the working directory (the project root in a normal run), with forward slashes. */
    static String repoRelative(String path) {
        try {
            java.nio.file.Path abs = java.nio.file.Paths.get(path).toAbsolutePath().normalize();
            java.nio.file.Path cwd = java.nio.file.Paths.get("").toAbsolutePath().normalize();
            java.nio.file.Path rel = abs.startsWith(cwd) ? cwd.relativize(abs) : abs;
            return rel.toString().replace('\\', '/');
        } catch (Exception e) {
            return path.replace('\\', '/');
        }
    }

    /**
     * A one-hunk unified diff from {@code before} to {@code after}: the lines between the first and the last changed line, with three
     * lines of context. Lines keep their own endings (a CRLF file stays CRLF), so `git apply` matches them exactly.
     */
    static String unifiedDiff(String path, String before, String after) {
        java.util.List<String> a = lines(before), b = lines(after);
        int p = 0;
        while (p < a.size() && p < b.size() && a.get(p).equals(b.get(p))) p++;
        int sfx = 0;
        while (sfx < a.size() - p && sfx < b.size() - p && a.get(a.size() - 1 - sfx).equals(b.get(b.size() - 1 - sfx))) sfx++;
        int start = Math.max(0, p - 3);
        int endA = Math.min(a.size(), a.size() - sfx + 3), endB = Math.min(b.size(), b.size() - sfx + 3);
        StringBuilder d = new StringBuilder();
        d.append("--- a/").append(path).append('\n').append("+++ b/").append(path).append('\n');
        d.append("@@ -").append(range(start, endA - start)).append(" +").append(range(start, endB - start)).append(" @@\n");
        for (int k = start; k < p; k++) line(d, ' ', a.get(k), k == a.size() - 1 && !before.endsWith("\n"));
        for (int k = p; k < a.size() - sfx; k++) line(d, '-', a.get(k), k == a.size() - 1 && !before.endsWith("\n"));
        for (int k = p; k < b.size() - sfx; k++) line(d, '+', b.get(k), k == b.size() - 1 && !after.endsWith("\n"));
        for (int k = a.size() - sfx; k < endA; k++) line(d, ' ', a.get(k), k == a.size() - 1 && !before.endsWith("\n"));
        return d.toString();
    }

    private static String range(int start, int len) {
        return len == 0 ? start + ",0" : (start + 1) + "," + len;
    }

    private static void line(StringBuilder d, char kind, String text, boolean noFinalNewline) {
        d.append(kind).append(text).append('\n');
        if (noFinalNewline) d.append("\\ No newline at end of file\n");
    }

    /** The lines of {@code s} without their '\\n' (a '\\r' stays part of the line); no trailing empty line for a final newline. */
    private static java.util.List<String> lines(String s) {
        java.util.List<String> out = new java.util.ArrayList<>(java.util.Arrays.asList(s.split("\n", -1)));
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        // every control character is escaped (a tab or form feed inside a locator would otherwise make the file invalid JSON)
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
