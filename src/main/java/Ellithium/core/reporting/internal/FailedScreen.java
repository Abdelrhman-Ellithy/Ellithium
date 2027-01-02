package Ellithium.core.reporting.internal;

import Ellithium.core.ai.internal.AtomicFiles;
import Ellithium.core.driver.DriverConfiguration;
import Ellithium.core.driver.MobileDriverType;
import Ellithium.core.logging.Logger;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.HasCapabilities;
import org.openqa.selenium.WebDriver;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.File;
import java.io.StringReader;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Keeps the element tree of the app screen on which a test failed, next to the picture of it. It holds the ids, texts and states that a
 * picture cannot show, so a locator can be repaired later without the device. A web page is not kept: its source is large and holds
 * hidden fields, scripts and data of the session.
 */
public final class FailedScreen {

    /** Android itself waits up to ten seconds for a screen that still moves before it reads the tree. */
    static final Duration PATIENCE = Duration.ofSeconds(12);
    /** In characters. Ten thousand elements take about six million. */
    static final int LARGEST = 8_000_000;
    private static final int DEEPEST = 1_000;
    private static final int WIDEST_INDENT = 40;

    /** These name a place in the app and never hold what somebody typed. Locators need them exactly as they are. */
    private static final Set<String> STRUCTURE = Set.of("resource-id", "class", "package", "type", "bounds");
    private static final List<String> EDITABLE = List.of("EditText", "TextField", "AutoCompleteTextView");
    private static final Set<String> TYPED = Set.of("text", "value");
    private static final Gson GSON = new Gson();

    private FailedScreen() {}

    /** A tree without secrets, and whether all of it is there. */
    record Tree(String xml, boolean complete) {}

    /**
     * Never throws, and ends after {@link #PATIENCE}: the result of the test is already known and must not depend on this. That the
     * session is gone at this moment is normal.
     *
     * @param picture the file of the picture, which does not have to exist. The tree gets the same name.
     * @param testId  the id of the test in the reports
     */
    public static void keep(WebDriver driver, DriverConfiguration device, File picture, String testId) {
        if (driver == null || device == null || !(device.getDriverType() instanceof MobileDriverType)) return;
        try {
            Tree tree = withoutSecrets(source(driver, PATIENCE), LARGEST);
            if (tree == null) {
                Logger.debug("The element tree of the failed screen was not kept: this is no screen of an app");
                return;
            }
            String name = picture.getName().replaceFirst("\\.[^.]*$", "");
            Path file = picture.toPath().resolveSibling(name + ".xml");
            String about = about(driver, device, picture.getName(), testId, tree.complete());
            AtomicFiles.writeString(file, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<?ellithium-screen " + about + "?>\n" + tree.xml());
            Reporter.attachFileToReport(file.toFile(), "Element Tree - " + name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            notKept(e);
        } catch (Throwable t) { // also a missing class or too little memory
            notKept(t);
        }
    }

    private static void notKept(Throwable why) {
        Logger.debug("The element tree of the failed screen was not kept: " + why.getClass().getSimpleName());
    }

    /** A call to a driver has no time limit of its own, so it runs beside this thread. */
    static String source(WebDriver driver, Duration patience) throws InterruptedException, ExecutionException, TimeoutException {
        FutureTask<String> call = new FutureTask<>(driver::getPageSource);
        Thread.ofVirtual().name("failed-screen").start(call);
        try {
            return call.get(patience.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            call.cancel(true);
        }
    }

    /** One line of JSON. Gson writes {@code <} and {@code >} as Unicode escapes, so no value can end the line that holds it. */
    private static String about(WebDriver driver, DriverConfiguration device, String picture, String testId, boolean complete) {
        Capabilities session = driver instanceof HasCapabilities known ? known.getCapabilities() : null;
        Map<String, Object> phone = new LinkedHashMap<>();
        put(phone, "platform", device.getDriverType().getName());
        put(phone, "version", capability(session, "platformVersion"));
        // The name is often the serial number of the phone, and the model says more.
        String model = capability(session, "deviceModel");
        put(phone, "name", model != null ? model : capability(session, "deviceName"));
        put(phone, "maker", capability(session, "deviceManufacturer"));
        Map<String, Object> about = new LinkedHashMap<>();
        about.put("schemaVersion", RunReport.SCHEMA_VERSION);
        about.put("runId", RunReport.runId());
        put(about, "testId", SecretMask.text(testId));
        about.put("time", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        about.put("device", phone);
        put(about, "app", firstKnown(session, "appPackage", "bundleId", "CFBundleIdentifier"));
        put(about, "activity", capability(session, "appActivity"));
        about.put("picture", picture);
        about.put("complete", complete);
        return GSON.toJson(about);
    }

    private static void put(Map<String, Object> about, String name, String value) {
        if (value != null && !value.isBlank()) about.put(name, value);
    }

    private static String firstKnown(Capabilities session, String... names) {
        for (String name : names) {
            String value = capability(session, name);
            if (value != null) return value;
        }
        return null;
    }

    private static String capability(Capabilities session, String name) {
        if (session == null) return null;
        Object value = session.getCapability("appium:" + name);
        if (value == null) value = session.getCapability(name);
        return value == null ? null : value.toString();
    }

    /**
     * Copies the elements and their attributes and nothing else. {@code null} when this is not the tree of an app. A source that cannot
     * be read to its end gives an error and no tree, because nobody could say what is hidden in the rest.
     */
    static Tree withoutSecrets(String source, int largest) throws XMLStreamException {
        if (source == null || source.isBlank()) return null;
        Set<String> shown = new HashSet<>();
        Tree tree = copy(source, largest, Set.of(), shown);
        // What stands in a password field can stand in another element too, for example in the description of the row around it.
        return shown.isEmpty() ? tree : copy(source, largest, Set.copyOf(shown), shown);
    }

    private static Tree copy(String source, int largest, Set<String> secrets, Set<String> shown) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        factory.setProperty("jdk.xml.maxElementDepth", String.valueOf(DEEPEST));
        XMLStreamReader in = factory.createXMLStreamReader(new StringReader(source));
        StringBuilder out = new StringBuilder(Math.min(source.length(), largest) + 1_000);
        Deque<String> open = new ArrayDeque<>();
        boolean unclosed = false; // the start tag of the last element, which ends with /> when nothing is inside
        while (in.hasNext()) {
            int event = in.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                if (open.isEmpty() && !isOfAnApp(in.getLocalName())) return null;
                if (out.length() > largest) {
                    return new Tree(close(out, open, unclosed), false);
                }
                if (unclosed) out.append(">\n");
                out.repeat(' ', Math.min(open.size(), WIDEST_INDENT)).append('<').append(in.getLocalName());
                attributes(in, out, secrets, shown);
                open.push(in.getLocalName());
                unclosed = true;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String name = open.pop();
                if (unclosed) {
                    out.append("/>\n");
                } else {
                    out.repeat(' ', Math.min(open.size(), WIDEST_INDENT)).append("</").append(name).append(">\n");
                }
                unclosed = false;
            }
        }
        return new Tree(out.toString(), true);
    }

    private static String close(StringBuilder out, Deque<String> open, boolean unclosed) {
        if (unclosed) out.append(">\n");
        while (!open.isEmpty()) out.append("</").append(open.pop()).append(">\n");
        return out.toString();
    }

    /** The elements of a native tree are named after the classes of the app. */
    private static boolean isOfAnApp(String root) {
        return root.equals("hierarchy") || root.equals("AppiumAUT") || root.startsWith("XCUIElementType") || root.indexOf('.') > 0;
    }

    private static void attributes(XMLStreamReader in, StringBuilder out, Set<String> secrets, Set<String> shown) {
        String own = secretIn(in);
        if (own != null && own.length() >= 4 && isCode(own)) shown.add(own);
        for (int i = 0; i < in.getAttributeCount(); i++) {
            String name = in.getAttributeLocalName(i);
            String value = in.getAttributeValue(i);
            if (!STRUCTURE.contains(name)) {
                if (own != null && TYPED.contains(name)) value = SecretMask.MASK;
                else if (own != null && own.length() > 2) value = value.replace(own, SecretMask.MASK);
                for (String secret : secrets) value = value.replace(secret, SecretMask.MASK);
                value = SecretMask.text(value);
            }
            out.append(' ').append(name).append("=\"");
            escape(value, out);
            out.append('"');
        }
    }

    /** What stands in this element and has to be hidden, or {@code null}. */
    private static String secretIn(XMLStreamReader in) {
        String text = value(in, "text", "value");
        if (text.isEmpty() || isHint(in, text)) return null;
        String type = in.getLocalName();
        if (isMarked(in, type)) return text;
        // A password that is shown with the eye button is no longer marked as one. Then only its name tells.
        boolean secret = isEditable(type) ? hasSecretName(in) || hasSecretLabel(in) : isSecretLabel(in, text);
        return secret ? text : null;
    }

    /** A label called "password" holds the word and no password. */
    private static boolean isSecretLabel(XMLStreamReader in, String text) {
        return hasSecretName(in) && text.length() >= 4 && isCode(text);
    }

    /** An empty field shows its hint as its text, and a list of elements needs that name. */
    private static boolean isHint(XMLStreamReader in, String text) {
        return "true".equals(value(in, "showing-hint")) || text.equals(value(in, "hint", "placeholderValue"));
    }

    private static boolean isMarked(XMLStreamReader in, String type) {
        return "true".equals(value(in, "password")) || type.endsWith("SecureTextField");
    }

    private static boolean isEditable(String type) {
        return EDITABLE.stream().anyMatch(type::endsWith) || type.equals("XCUIElementTypeTextView");
    }

    private static boolean hasSecretName(XMLStreamReader in) {
        String id = value(in, "resource-id");
        return SecretMask.isSecretName(id.substring(id.lastIndexOf('/') + 1)) || SecretMask.isSecretName(value(in, "name"));
    }

    private static boolean hasSecretLabel(XMLStreamReader in) {
        return SecretMask.isSecretName(value(in, "hint", "placeholderValue")) || SecretMask.isSecretName(value(in, "content-desc", "label"));
    }

    /** A word with a digit or a sign in it, or a number in groups. {@code At least 8 characters} is none. */
    private static boolean isCode(String text) {
        boolean space = text.chars().anyMatch(Character::isWhitespace);
        boolean letter = text.chars().anyMatch(Character::isLetter);
        boolean other = text.chars().anyMatch(c -> !Character.isLetter(c) && !Character.isWhitespace(c) && !isDot(c));
        return other && !(space && letter);
    }

    /** What a field shows instead of the letters of a password. */
    private static boolean isDot(int c) {
        return c == '\u2022' || c == '\u25CF' || c == '*';
    }

    private static String value(XMLStreamReader in, String... names) {
        for (String name : names) {
            String value = in.getAttributeValue(null, name);
            if (value != null && !value.isEmpty()) return value;
        }
        return "";
    }

    private static void escape(String value, StringBuilder out) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\n', '\r', '\t' -> out.append("&#").append((int) c).append(';'); // a plain one would become a space
                default -> out.append(c);
            }
        }
    }
}
