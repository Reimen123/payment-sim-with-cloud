package lv.practice.healthchecker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;

/**
 * Scheduled health check for payment-sim. If the app is unhealthy the function throws,
 * which shows up in the Lambda "Errors" metric - and that is what the CloudWatch alarm watches.
 */
public class HealthChecker implements RequestHandler<Map<String, Object>, String> {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Override
    public String handleRequest(Map<String, Object> input, Context context) {
        String baseUrl = System.getenv("APP_URL");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("APP_URL environment variable is not set");
        }

        long start = System.currentTimeMillis();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/health"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            long latencyMs = System.currentTimeMillis() - start;

            context.getLogger().log(String.format(
                    "{\"check\":\"health\",\"httpStatus\":%d,\"latencyMs\":%d}", response.statusCode(), latencyMs));

            if (response.statusCode() != 200) {
                throw new IllegalStateException("Unhealthy: HTTP " + response.statusCode());
            }
            return "OK";
        } catch (IOException e) {
            throw new IllegalStateException("Health check failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Health check interrupted", e);
        }
    }
}
