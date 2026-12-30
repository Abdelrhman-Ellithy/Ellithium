# API

Every method below exists in the library. If a method is not here, look it up in the library before using it.

- [Drivers](#drivers)
- [DriverActions](#driveractions)
- [Assertions](#assertions)
- [Databases](#databases)
- [Test data and files](#test-data-and-files)
- [API environments](#api-environments)

## Drivers

Package `Ellithium.core.driver`.

| Class | Use | Example |
| --- | --- | --- |
| `LocalDriverConfig` | Browser on this machine | `new LocalDriverConfig(LocalDriverType.Chrome).setHeadlessMode(HeadlessMode.True)` |
| `RemoteDriverConfig` | Selenium Grid | `new RemoteDriverConfig(RemoteDriverType.REMOTE_Chrome, gridUrl, capabilities)` |
| `MobileDriverConfig` | Appium | `new MobileDriverConfig(MobileDriverType.Android, appiumUrl).setDeviceName("Pixel 8").setApp("app.apk")` |
| `CloudMobileDriverConfig` | Device cloud | `new CloudMobileDriverConfig(CloudProviderType.BROWSERSTACK, user, accessKey)` |

Pass any of them to `DriverFactory.getNewDriver(config)`.

- `DriverFactory`: `getCurrentDriver()`, `quitDriver()`, `isDriverAlive()`, `getNewLocalDriver(type)`, `getNewLocalDriver(type, headless)`
- Web options (local and remote): `setHeadlessMode`, `setPrivateMode`, `setPageLoadStrategy`, `setWebSecurityMode`, `setSandboxMode`, `setCapabilities`
- Values: `LocalDriverType` Chrome, Edge, Safari, FireFox. `RemoteDriverType` REMOTE_Chrome, REMOTE_Edge, REMOTE_Safari, REMOTE_FireFox. `MobileDriverType` Android, IOS. `CloudProviderType` BROWSERSTACK, SAUCE_LABS, LAMBDATEST, LOCAL. `HeadlessMode` and `PrivateMode` True, False. `PageLoadStrategyMode` Normal, Eager. `WebSecurityMode` SecureMode, AllowUnsecure. `SandboxMode` Sandbox, NoSandboxMode.

`@WithDriver` on a TestNG method opens and closes the browser and fills the method's parameters. See [examples.md](examples.md#browser-from-an-annotation).

## DriverActions

`new DriverActions<>(driver)` from `Ellithium.Utilities.interactions`.

**Waiting:** an action waits for its element first, up to `defaultElementWaitTimeout` in `config.properties` (5 seconds). To wait longer for one call, add the time at the end:

| Methods | Extra values |
| --- | --- |
| `elements()`, `waits()`, `getDropdownSelectedOptions`, `hoverAndClick`, `rightClick`, `doubleClick`, `javascriptClick` | `int timeoutSeconds`, or `int timeoutSeconds, int pollingMilliseconds` |
| `uploadFile`, `uploadMultipleFiles`, `selectDropdownBy…`, `deselect…` | both together: `int timeoutSeconds, int pollingMilliseconds` |
| `hoverOverElement` | only `int timeoutSeconds` |
| drag, slider, the other `JSActions()` and touch methods | none, or in a different order: look them up |

A `waits()` method throws an exception when the time is over, so it needs no assertion. The `is…` checks return `false` instead. `isElementPresent` also waits the full time before it returns `false`; to check that something is gone, use `waitForElementToDisappear`.

**`elements()`**
- Act: `sendData(By, String)`, `sendData(By, Keys)`, `clickOnElement(By)`, `clearElement(By)`, `uploadFile(By, String path)`, `uploadMultipleFiles(By, String[])`, `scrollIntoView(By)`, `clickOnMultipleElements(By)`
- Read: `getText(By)`, `getAttributeValue(By, String)`, `getPropertyValue(By, String)`, `getTextFromMultipleElements(By)`, `getAttributeFromMultipleElements(By, String)`
- Check: `isElementDisplayed(By)`, `isElementPresent(By)`, `isElementEnabled(By)`, `isElementSelected(By)`, `isElementClickable(By)`, `isTextEqual(By, String)`, `isTextContains(By, String)`, `isAttributeContains(By, String attribute, String value)`

**`waits()`**
- Element: `waitForElementToBeVisible`, `waitForElementToBeClickable`, `waitForElementPresence`, `waitForElementToDisappear`, `waitForElementToBeEnabled`, `waitForElementToBeSelected`, `waitForTextToBePresentInElement(By, String)`, `waitForElementAttributeToBe(By, String, String)`
- Count: `waitForNumberOfElementsToBe(By, int)`, `waitForNumberOfElementsToBeMoreThan(By, int)`, `waitForNumberOfElementsToBeLessThan(By, int)`, `waitForVisibilityOfAllElements(By)`
- Page: `waitForUrlContains(String)`, `waitForUrlToBe(String)`, `waitForTitleContains(String)`, `waitForTitleIs(String)`, `waitForNumberOfWindowsToBe(int)`

**`select()`** `selectDropdownByText(By, String)`, `selectDropdownByValue(By, String)`, `selectDropdownByIndex(By, int)`, `getDropdownSelectedOptions(By)` (a `List<String>` with the visible texts), `deselectAll(By)`

**`mouse()`** `hoverOverElement(By)`, `hoverAndClick(By hover, By click)`, `dragAndDrop(By source, By target)`, `dragAndDropByOffset(By, int x, int y)`, `rightClick(By)`, `doubleClick(By)`, `moveSliderTo(By slider, By range, float value)`

**`frames()`** `switchToFrameByElement(By)`, `switchToFrameByNameOrID(String)`, `switchToFrameByIndex(int)`, `switchToDefaultContent()`

**`windows()`** `switchToNewWindow(String title)`, `switchToPopupWindow(String title)`, `closePopupWindow()`, `switchToLastWindow()`, `switchToWindowByIndex(int)`, `closeCurrentWindow()`, `getNumberOfWindows()`, `maximizeWindow()`, `setWindowSize(int, int)`

**`alerts()`** `accept()`, `dismiss()`, `getText()`, `sendData(String)`

**`cookies()`** `addCookie(Cookie)`, `getCookies()`, `getCookieNamed(String)`, `deleteCookieNamed(String)`, `deleteAllCookies()`

**`navigation()`** `navigateToUrl(String)`, `refreshPage()`, `navigateBack()`, `navigateForward()`

**`JSActions()`** `javascriptClick(By)`, `scrollToElement(By)`, `scrollByOffset(int, int)`, `setElementValueUsingJS(By, String)`, `uploadFileUsingJS(By, String)`

**`network()`** `mockJsonResponse(String urlPattern, String json)`, `mockResponse(String urlPattern, int status, String contentType, String body)`, `authenticate(String user, String password)`, `reset()`, `close()`

**`mobileActions()`** needs a driver typed as `AndroidDriver` or `IOSDriver`: `tap(By)`, `doubleTap(By)`, `longPress(By)`, `swipe(By, String direction, double percent)`, `scroll(By, String direction)`, `pinch(By, boolean zoomIn, double percent)`, `drag(By, double endX, double endY)`, `w3cTap(int x, int y)`, `setSetting(String, Object)`

Shadow DOM needs nothing extra: an element inside an open shadow root is found with a normal locator. A path through a known host is written `By.cssSelector("host-card >>> button")`.

## Assertions

`Ellithium.Utilities.assertion.AssertionExecutor`. The actual value comes first, the expected value second. The last text is the message in the report.

- `AssertionExecutor.hard`: static methods, stop at the first failure
- `new AssertionExecutor.soft()`: collects failures until `assertAll()`. Without `assertAll()` the test passes whatever happened.
- `AssertionExecutor.assertThat(value)`: chained checks, such as `assertThat(text).contains("Paid").isNotBlank()`

Common checks: `assertTrue`, `assertFalse`, `assertEquals`, `assertNotEquals`, `assertNull`, `assertNotNull`, `assertContains`, `assertStartsWith`, `assertMatches`, `assertEmpty`, `assertNotEmpty`, `assertGreaterThan`, `assertLessThan`, `assertBetween`, `assertListEquals`.

## Databases

Package `Ellithium.core.DB`. Only SQLite is built in, see [setup.md](setup.md#database-libraries).

**`SQLDatabaseProvider`**
- `new SQLDatabaseProvider(SQLDBType.MY_SQL, user, password, host, port, database)`: every value is text, the port as well
- `new SQLDatabaseProvider(SQLDBType.SQLITE, "path/to/file.db")`: creates the file, but not its folder. Example: [examples.md](examples.md#database-check)
- `SQLDBType`: MY_SQL, SQL_SERVER, POSTGRES_SQL, ORACLE_SID, ORACLE_SERVICE_NAME, IBM_DB2, SQLITE
- `executeQuery(String)` returns a `CachedRowSet` and declares `SQLException`.
- `executeUpdate(String)` runs any other statement. It returns `true` if rows changed, so `CREATE TABLE` returns `false`. A failed statement throws an exception.
- `getRowCount(String table)` returns an `int`. It throws `SQLRuntimeException` when the table does not exist, and so does `executeQuery`.
- `executeBatchInsert(String sql, List<List<Object>> rows)` returns the number of rows. Also `getColumnNames(String table)` and `closeConnection()`.
- `executeInTransaction(connection -> …)` commits at the end and rolls back on an error. Use a `PreparedStatement` in it for values that come from outside.

**`MongoDatabaseProvider`** `(connectionString, database)`: `getDocument(collection, id)`, `insertDocument(collection, document)`, `updateDocument(collection, id, update)`, `deleteDocument(collection, id)`, `getCollection(name)`, `closeConnection()`

**`RedisDatabaseProvider`** `(connectionString)` or `(host, port)`: `set`, `get`, `setWithExpiry(key, value, seconds)`, `hset`, `hgetAll`, `lpush`, `lrange`, `sadd`, `smembers`, `exists`, `delete`, `closeConnection()`

**`CouchbaseDatabaseProvider`** `(host, user, password, bucket)`: `get(id)`, `insert(id, json)`, `upsert(id, json)`, `exists(id)`, `delete(id)`, `executeQuery(String)`, `closeConnection()`

## Test data and files

`Ellithium.Utilities.generators.TestDataGenerator`, all static:
- People: `getRandomPerson()`, `getRandomFullName()`, `getRandomEmail()`, `getUniqueEmail()`, `getUniqueUsername()`, `getRandomPhoneNumber()`, `getRandomPassword(min, max, upperCase, digits, special)`
- Payment: `getRandomCreditCardNumber()`, `getRandomCreditCardExpiry()`, `getRandomBankAccountNumber(countryCode)`
- Limits and bad input: `getBoundaryNumbers(min, max)` returns a `List<Long>`: one below, on and one above each limit. `getBoundaryStrings(minLength, maxLength)` returns a `List<String>` with texts of those lengths, so for 1 and 50 the lengths are 0, 1, 2, 49, 50 and 51. Also `getInvalidEmails()`, `getSpecialTexts()`
- Dates and numbers: `getRandomFutureDate(maxDays)`, `getRandomPastDate(maxDays)`, `getRandomInt(min, max)`
- `setSeed(number)` repeats the same values, which helps to reproduce a failure

`Ellithium.Utilities.helpers`: `JsonHelper.getJsonData(path)`, `CSVHelper`, `ExcelHelper.getExcelData(path, sheet)`, `PropertyHelper.getDataFromProperties(path, key)`, `PDFHelper`. They throw `FileHelperException` when the file or the Excel sheet is missing; only `PropertyHelper` returns `null`.

## API environments

`Ellithium.core.API.Environment` keeps values such as tokens and ids between API tests: `new Environment("staging")`, `set(key, value)`, `get(key)`, `getAsInteger(key)`, `has(key)`, `remove(key)`.
