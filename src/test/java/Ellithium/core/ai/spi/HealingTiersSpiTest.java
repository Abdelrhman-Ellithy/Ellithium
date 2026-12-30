package Ellithium.core.ai.spi;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.HealingRequest;
import org.openqa.selenium.By;
import org.testng.Assert;
import org.testng.annotations.Test;

public class HealingTiersSpiTest {

    @Test
    public void testTierContractProperties() {
        Tier1AlgorithmicHealer t1 = new Tier1AlgorithmicHealer();
        Assert.assertEquals(t1.order(), 1);
        Assert.assertFalse(t1.persistsOwnHeal(), "Tier 1 persistence is deferred to orchestrator");

        Tier2EnsembleHealer t2 = new Tier2EnsembleHealer();
        Assert.assertEquals(t2.order(), 2);
        Assert.assertFalse(t2.persistsOwnHeal(), "Tier 2 persistence is deferred to orchestrator");

        Tier3LLMHealer t3 = new Tier3LLMHealer();
        Assert.assertEquals(t3.order(), 3);
        Assert.assertTrue(t3.persistsOwnHeal(), "Tier 3 persists own heal");
    }

    @Test
    public void testTierAvailabilityMatchesConfig() {
        Tier1AlgorithmicHealer t1 = new Tier1AlgorithmicHealer();
        Assert.assertEquals(t1.isAvailable(), AIConfigLoader.isTier1Enabled());

        Tier2EnsembleHealer t2 = new Tier2EnsembleHealer();
        Assert.assertEquals(t2.isAvailable(), AIConfigLoader.isTier2Enabled());

        Tier3LLMHealer t3 = new Tier3LLMHealer();
        if (!AIConfigLoader.isTier3Enabled() || AIConfigLoader.getLlmApiKey() == null || AIConfigLoader.getLlmApiKey().isBlank()) {
            Assert.assertFalse(t3.isAvailable());
        }
    }
    private static HealingRequest tier2Request(Ellithium.core.ai.models.ElementFingerprint baseline) {
        return new HealingRequest(org.mockito.Mockito.mock(org.openqa.selenium.WebDriver.class), By.id("billing-address"),
                new StackTraceElement[0], "sendData", "fillBilling", "billingAddress", "billing-address", baseline, null);
    }

    @Test
    public void ensembleAbstentionIsFinalAndTheResolverRunsOnlyWithoutTheModel() {
        try (org.mockito.MockedStatic<Ellithium.core.ai.healing.EnsembleHealer> ens = org.mockito.Mockito.mockStatic(Ellithium.core.ai.healing.EnsembleHealer.class);
             org.mockito.MockedStatic<Ellithium.core.ai.healing.SemanticLocatorResolver> slr =
                     org.mockito.Mockito.mockStatic(Ellithium.core.ai.healing.SemanticLocatorResolver.class)) {
            ens.when(Ellithium.core.ai.healing.EnsembleHealer::isAvailable).thenReturn(true);
            ens.when(() -> Ellithium.core.ai.healing.EnsembleHealer.tryEnsembleHeal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(null);
            Tier2EnsembleHealer t2 = new Tier2EnsembleHealer();

            Assert.assertNull(t2.heal(tier2Request(null)), "cold: the ensemble abstained");
            slr.verifyNoInteractions();

            Assert.assertNull(t2.heal(tier2Request(new Ellithium.core.ai.models.ElementFingerprint())), "warm: the calibrated gate abstained");
            slr.verifyNoInteractions();

            ens.when(Ellithium.core.ai.healing.EnsembleHealer::isAvailable).thenReturn(false);
            t2.heal(tier2Request(null));
            slr.verify(() -> Ellithium.core.ai.healing.SemanticLocatorResolver.trySemanticHealOutcome(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("fillBilling"), org.mockito.ArgumentMatchers.eq("billingAddress"),
                    org.mockito.ArgumentMatchers.eq("sendData"), org.mockito.ArgumentMatchers.eq("billing-address"),
                    org.mockito.ArgumentMatchers.isNull()), org.mockito.Mockito.times(1));
        }
    }
}
