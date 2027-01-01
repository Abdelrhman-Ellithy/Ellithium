package Ellithium.core.API;

import Ellithium.core.execution.listener.APIListener;
import Ellithium.core.reporting.internal.SecretMask;
import io.qameta.allure.Allure;
import io.qameta.allure.http.HttpExchange;
import io.qameta.allure.http.HttpExchangeBody;
import io.qameta.allure.http.HttpExchangeNameValue;
import io.qameta.allure.http.HttpExchangeRequest;
import io.qameta.allure.http.HttpExchangeResponse;
import io.qameta.allure.restassured.AllureRestAssured;
import io.restassured.filter.FilterContext;
import io.restassured.http.Header;
import io.restassured.internal.support.Prettifier;
import io.restassured.response.Response;
import io.restassured.specification.FilterableRequestSpecification;
import io.restassured.specification.FilterableResponseSpecification;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Attaches every API call to the report, without its secrets. Allure itself hides headers, cookies and parameters by their exact name
 * and leaves the bodies as they are. It is still an {@link AllureRestAssured}, so {@code noFiltersOfType(AllureRestAssured.class)}
 * goes on working.
 */
final class ApiExchangeReport extends AllureRestAssured {

    private static final String NAME = "HTTP exchange";

    @Override
    public Response filter(FilterableRequestSpecification request, FilterableResponseSpecification expected, FilterContext context) {
        if (Allure.getLifecycle().getCurrentExecutableKey().isEmpty()) {
            return context.next(request, expected);
        }
        long start = System.currentTimeMillis();
        HttpExchangeRequest sent = sent(request);
        Response response = context.next(request, expected);
        Allure.addHttpExchange(NAME, HttpExchange.builder(sent)
                .setResponse(received(response, hiddenHeaders(request)))
                .setStart(start)
                .setStop(System.currentTimeMillis())
                .build());
        return response;
    }

    private static HttpExchangeRequest sent(FilterableRequestSpecification request) {
        HttpExchangeRequest.Builder sent = HttpExchangeRequest.builder(request.getMethod(), SecretMask.text(request.getURI()));
        Set<String> hidden = hiddenHeaders(request);
        request.getHeaders().forEach(header -> sent.addHeader(header.getName(), header(header, hidden)));
        request.getCookies().forEach(cookie -> sent.addCookie(cookie.getName(), SecretMask.MASK));
        request.getQueryParams().forEach((name, value) -> sent.addQuery(name, SecretMask.value(name, String.valueOf(value))));
        List<HttpExchangeNameValue> form = new ArrayList<>();
        request.getFormParams().forEach((name, value) -> form.add(field(name, value)));
        Object body = request.getBody();
        if (body != null) {
            sent.setBody(body(new Prettifier().getPrettifiedBodyIfPossible(request), request.getContentType(), form));
        } else if (!form.isEmpty()) {
            sent.setBody(HttpExchangeBody.form(form));
        }
        return sent.build();
    }

    private static HttpExchangeResponse received(Response response, Set<String> hidden) {
        HttpExchangeResponse.Builder received = new HttpExchangeResponse.Builder();
        received.setStatus(response.getStatusCode()).setStatusText(response.getStatusLine());
        response.getHeaders().forEach(header -> received.addHeader(header.getName(), header(header, hidden)));
        String body = response.getBody().asString();
        if (body != null && !body.isEmpty()) {
            received.setBody(body(body, response.getContentType(), List.of()));
        }
        return received.build();
    }

    /** The names that Ellithium always hides in headers, and the ones from {@code LogConfig.blacklistHeader} of the test. */
    private static Set<String> hiddenHeaders(FilterableRequestSpecification request) {
        Set<String> hidden = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        hidden.addAll(APIListener.getSensitiveFields());
        if (request.getConfig() != null) hidden.addAll(request.getConfig().getLogConfig().blacklistedHeaders());
        return hidden;
    }

    private static String header(Header header, Set<String> hidden) {
        return hidden.contains(header.getName()) ? SecretMask.MASK : SecretMask.value(header.getName(), header.getValue());
    }

    private static HttpExchangeBody body(String body, String type, List<HttpExchangeNameValue> form) {
        String shown = SecretMask.body(body);
        return new HttpExchangeBody(type, "utf8", shown, null, null, form, List.of(), null);
    }

    private static HttpExchangeNameValue field(String name, Object value) {
        return new HttpExchangeNameValue(name, SecretMask.value(name, String.valueOf(value)));
    }
}
