# Settings

The files are in `src/main/resources/properties` of the project and are created by the first `mvn clean test`. Every setting has a comment there. After an upgrade, new settings are added and the user's values stay.

## config.properties

| Setting | Default | Meaning |
| --- | --- | --- |
| `retryCountOnFailure` | `0` | How often a failed test runs again |
| `defaultElementWaitTimeout` | `5` | Seconds an action waits for its element |
| `defaultElementPollingTime` | `50` | Milliseconds between two looks |
| `recordGUITestExecution` | `true` | Record a video of web and mobile tests |
| `attachRecordedGUITestExecutionToReportOnlyOnFailure` | `false` | Attach the video only when the test fails |
| `ellithium.agentSkill.enabled` | `true` | Add this skill to the project when it is missing |

## ai-config.properties

| Setting | Default | Meaning |
| --- | --- | --- |
| `ai.healing.strategy` | `HEAL_AND_NOTIFY` | `DISABLED`, `HEAL_AND_CONTINUE`, `HEAL_AND_NOTIFY` or `SUGGEST_ONLY` (log a repair, do not use it) |
| `ai.execution.mode` | `CI` | `CI` reports only, `LOCAL` edits page objects, `PROPOSAL_ONLY` writes a patch file to review |
| `ai.healing.waits.enabled` | `true` | Heal in explicit waits as well |
| `ai.healing.failOnSuspectHeal` | `true` | Mark a test that failed after a repair, because the repair may be the cause |
| `ai.healing.ciAlertThreshold` | `-1` | Write an alert when this many locators were healed, `-1` is off |
| `ai.gate.wrongCost` | `3.0` | How many correct repairs one wrong repair costs. Higher declines more often |
| `ai.onnx.similarityThreshold` | `0.70` | Lowest score the local model may accept |
| `ai.tier3.enabled` | `false` | Ask a language model when the local tiers decline |
| `ai.llm.provider`, `ai.llm.model`, `ai.llm.baseUrl` | Gemini | Which language model |
| `ai.llm.apiKey` | `${LLM_API_KEY}` | Read from this environment variable. Never write the key itself |
| `ai.vision.allowWeb`, `ai.vision.allowMobile` | `false` | Send screenshots to the language model. Keep off where personal data is visible |

Providers for `ai.llm.provider`: `openai`, `anthropic` or `claude`, `gemini`, `deepseek`, `groq`, `qwen`, `local`. For another one, name a class that implements `Ellithium.Utilities.ai.LLMProvider` in `ai.llm.providerClass`.

To switch all healing off at once on one machine, create an empty file `.ellithium/ai-disable` in the user's home folder.

A test that must prove an element is **absent** should use `isElementPresent` or `waitForElementToDisappear`, because these two never heal. To keep a presence wait from healing, pass `false` as the last value: `waitForElementPresence(locator, false)`.

## allure.properties

`allure.generate.report` (default `false`) writes the HTML report after the run. `allure.open.afterExecution` (default `false`) also opens it.

## notifications.properties

E-mail and Slack messages after a run. `notification.enabled` switches both off together. Address and password come from the environment variables `EMAIL_USERNAME`, `EMAIL_PASSWORD` and `EMAIL_TO_NOTIFY`. Slack needs `notification.slack.enabled` and `notification.slack.webhook.url`.
