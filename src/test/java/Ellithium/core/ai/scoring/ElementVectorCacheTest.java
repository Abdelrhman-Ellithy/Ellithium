package Ellithium.core.ai.scoring;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class ElementVectorCacheTest {

    private ElementVectorCache cache;

    @BeforeMethod
    public void setUp() {
        ElementVectorCache.setDocCacheEnabled(true);
        cache = ElementVectorCache.getInstance();
        cache.clearDocCache();
    }

    @AfterMethod
    public void tearDown() {
        cache.clearDocCache();
        ElementVectorCache.setDocCacheEnabled(true);
    }

    @Test
    public void getByDoc_nullOrEmptyKey_returnsNull() {
        Assert.assertNull(cache.getByDoc(null));
        Assert.assertNull(cache.getByDoc(""));
    }

    @Test
    public void putByDoc_thenGet_returnsSameVector() {
        float[] v = {1f, 2f, 3f};
        cache.putByDoc("v|button save", v);
        Assert.assertSame(cache.getByDoc("v|button save"), v);
    }

    @Test
    public void putByDoc_nullKeyOrVector_isIgnored() {
        cache.putByDoc(null, new float[]{1f});
        cache.putByDoc("v|a", null);
        Assert.assertNull(cache.getByDoc("v|a"));
    }

    @Test
    public void overwriteKey_replacesVector() {
        cache.putByDoc("v|a", new float[]{1f});
        float[] second = {2f};
        cache.putByDoc("v|a", second);
        Assert.assertSame(cache.getByDoc("v|a"), second);
    }

    @Test
    public void disabledCache_missesAndStoresNothing_thenReEnableRestoresNothingWritten() {
        float[] v = {1f};
        cache.putByDoc("v|a", v);
        ElementVectorCache.setDocCacheEnabled(false);
        Assert.assertNull(cache.getByDoc("v|a"), "disabled cache must miss");
        cache.putByDoc("v|b", v);
        ElementVectorCache.setDocCacheEnabled(true);
        Assert.assertSame(cache.getByDoc("v|a"), v, "warmed entry survives a disable/enable cycle");
        Assert.assertNull(cache.getByDoc("v|b"), "writes while disabled are dropped");
    }

    @Test
    public void clearDocCache_removesEverything() {
        cache.putByDoc("v|a", new float[]{1f});
        cache.clearDocCache();
        Assert.assertNull(cache.getByDoc("v|a"));
    }
}
