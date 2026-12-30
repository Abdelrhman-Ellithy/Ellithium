package Ellithium.core.ai.healing;

import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Windows: ONNX Runtime and the model-crypto library load from ONE reusable cache instead of leaking a copy into %TEMP% per JVM. */
public class OrtNativeCacheTest {

    @Test
    public void onnxRuntimeLoadsFromTheReusableCacheAndLeaksNothing() throws Exception {
        if (!OrtNativeCache.isWindows()) throw new SkipException("the per-JVM native-library leak is Windows-only");
        OrtNativeCache.prepare();
        String dir = System.getProperty("onnxruntime.native.path");
        Assert.assertNotNull(dir, "onnxruntime.native.path not set");
        Assert.assertTrue(Files.isRegularFile(Paths.get(dir, "onnxruntime.dll")), "cached onnxruntime.dll missing");
        Assert.assertTrue(Paths.get(dir).startsWith(OrtNativeCache.root()), "cache outside %TEMP%\\ellithium-native: " + dir);
        // initialise ONNX Runtime (and the model-crypto library) in this JVM
        Class<?> env = Class.forName("ai.onnxruntime.OrtEnvironment");
        Assert.assertNotNull(env.getMethod("getEnvironment").invoke(null));
        Ellithium.core.ai.crypto.ModelDecryptor.decryptModel();
        // THIS JVM's ONNX Runtime temp directory (other processes on the machine may still leak theirs): empty, or already removed
        java.lang.reflect.Field f = Class.forName("ai.onnxruntime.OnnxRuntime").getDeclaredField("tempDirectory");
        f.setAccessible(true);
        Path own = (Path) f.get(null);
        if (own != null && Files.isDirectory(own)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(own)) {
                Assert.assertFalse(files.iterator().hasNext(), "this JVM leaked native libraries into " + own);
            }
        }
        Assert.assertEquals(System.getProperty("onnxruntime.native.path"), dir, "ONNX Runtime loaded from somewhere else");
        // the model-crypto library is served from the same cache (one verified copy per version), never a per-JVM %TEMP% file
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(OrtNativeCache.root(), "ellcrypto-*.dll")) {
            Assert.assertTrue(ds.iterator().hasNext(), "model-crypto library not cached in " + OrtNativeCache.root());
        }
    }
}
