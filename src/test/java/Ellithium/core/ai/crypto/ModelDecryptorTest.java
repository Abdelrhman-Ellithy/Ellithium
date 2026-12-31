package Ellithium.core.ai.crypto;

import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;

public class ModelDecryptorTest {

    @Test
    public void testIsModelResourcePresent() {
        boolean present = ModelDecryptor.isModelResourcePresent();
        // Encrypted model is bundled in src/main/resources
        Assert.assertTrue(present);
    }

    @Test
    public void testLoadTokenizer() {
        byte[] tokenizerBytes = ModelDecryptor.loadTokenizer();
        Assert.assertNotNull(tokenizerBytes);
        Assert.assertTrue(tokenizerBytes.length > 0);

        String json = new String(tokenizerBytes, StandardCharsets.UTF_8);
        Assert.assertTrue(json.contains("model") || json.contains("tokenizer") || json.contains("vocab"));
    }

    @Test
    public void testDecryptModel_gracefulHandling() {
        // Depending on OS architecture and native library presence, decryptModel returns byte[] or null gracefully
        byte[] model = ModelDecryptor.decryptModel();
        if (model != null) {
            Assert.assertTrue(model.length > 0);
        }
    }

    @Test
    public void rankingFilesAreDecryptedInMemoryAndNotReadableInTheJar() {
        for (String name : new String[]{"tree_fusion_v3", "gate_bayes_v3", "fusion_parametric_v3"}) {
            String path = "/Ellithium-fusion/" + name + ".json.enc";
            if (ModelDecryptor.class.getResource(path) == null) throw new SkipException("the encrypted files are only on the release machine");
            String json = new String(ModelDecryptor.decryptResource(path), StandardCharsets.UTF_8);
            Assert.assertTrue(json.startsWith("{") && json.contains("\"model_version\""), name);
            Assert.assertNull(ModelDecryptor.class.getResource("/Ellithium-fusion/" + name + ".json"), name + " must not be packaged as plain text");
        }
    }

    @Test
    public void aMissingEncryptedFileIsReportedByName() {
        IllegalStateException e = Assert.expectThrows(IllegalStateException.class, () -> ModelDecryptor.decryptResource("/Ellithium-fusion/none.json.enc"));
        Assert.assertTrue(e.getMessage().contains("none.json.enc"), e.getMessage());
    }
}
