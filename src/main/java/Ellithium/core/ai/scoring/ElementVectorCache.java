package Ellithium.core.ai.scoring;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared, bounded cache of document-string embedding vectors for the local Tier-2 model.
 *
 * <p>Keys are {@code MODEL_VERSION + "|" + documentString}: an identical document always embeds to the
 * identical vector, so entries are immutable and never need invalidation on navigation or DOM mutation.
 * Parallel suites share the cache, so identical navigation/button documents are embedded once.</p>
 *
 * <p>The cache can be disabled (every lookup misses, nothing is stored) with the system property
 * {@code ellithium.ai.docCache.enabled=false} or {@link #setDocCacheEnabled(boolean)}.</p>
 */
public class ElementVectorCache {

    public static final String DOC_CACHE_ENABLED_PROPERTY = "ellithium.ai.docCache.enabled";
    private static final int SHARED_DOC_MAX_ENTRIES = 4_096;

    private static volatile Boolean docCacheOverride = null;

    private static final Map<String, float[]> SHARED_DOC_VECTORS = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > SHARED_DOC_MAX_ENTRIES;
                }
            });

    private static final ElementVectorCache INSTANCE = new ElementVectorCache();

    private ElementVectorCache() {}

    public static ElementVectorCache getInstance() { return INSTANCE; }

    /** Overrides the system property: {@code false} disables reads and writes, {@code true} enables them. */
    public static void setDocCacheEnabled(boolean enabled) { docCacheOverride = enabled; }

    /** True unless disabled via {@link #setDocCacheEnabled(boolean)} or {@code -Dellithium.ai.docCache.enabled=false}. */
    public static boolean isDocCacheEnabled() {
        Boolean o = docCacheOverride;
        if (o != null) return o;
        return !"false".equalsIgnoreCase(System.getProperty(DOC_CACHE_ENABLED_PROPERTY, "true").trim());
    }

    /** Returns the cached embedding for a versioned document key, or {@code null}. */
    public float[] getByDoc(String versionedDocKey) {
        return getSharedDoc(versionedDocKey);
    }

    /** Stores an embedding keyed by {@code modelVersion + "|" + docString}. */
    public void putByDoc(String versionedDocKey, float[] vector) {
        putSharedDoc(versionedDocKey, vector);
    }

    /** Clears the document vector cache. */
    public void clearDocCache() {
        clearSharedDocCache();
    }

    public static float[] getSharedDoc(String versionedDocKey) {
        if (versionedDocKey == null || versionedDocKey.isEmpty() || !isDocCacheEnabled()) return null;
        return SHARED_DOC_VECTORS.get(versionedDocKey);
    }

    public static void putSharedDoc(String versionedDocKey, float[] vector) {
        if (versionedDocKey != null && !versionedDocKey.isEmpty() && vector != null && isDocCacheEnabled()) {
            SHARED_DOC_VECTORS.put(versionedDocKey, vector);
        }
    }

    public static void clearSharedDocCache() {
        SHARED_DOC_VECTORS.clear();
    }
}
