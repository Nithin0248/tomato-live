package tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import tomato.core.Config;
import tomato.core.Json;

/** Chat-completions with tool calling; works with any OpenAI-compatible endpoint. */
public final class LlmClient {
    public interface Tools {
        Object call(String name, JsonNode arguments);
    }

    public record Answer(String text, List<String> toolsUsed) {}

    private final Config config;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmClient(Config config) {
        this.config = config;
    }

    public boolean enabled() {
        return !config.llmApiKey.isEmpty();
    }

    public Answer ask(String system, String question, List<Object> toolSpecs, Tools tools) throws IOException, InterruptedException {
        List<Object> messages = new ArrayList<>();
        messages.add(Json.obj("role", "system", "content", system));
        messages.add(Json.obj("role", "user", "content", question));
        List<String> used = new ArrayList<>();
        for (int turn = 0; turn < 5; turn++) {
            Map<String, Object> payload = Json.obj("model", config.llmModel, "temperature", 0, "messages", messages, "tools", toolSpecs,
                    "tool_choice", turn == 0 ? "required" : "auto");
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.llmBaseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + config.llmApiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload))).build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("LLM returned HTTP " + response.statusCode());
            JsonNode message = Json.parse(response.body()).path("choices").path(0).path("message");
            JsonNode calls = message.path("tool_calls");
            if (!calls.isArray() || calls.isEmpty()) {
                String text = message.path("content").asText("").trim();
                if (text.isEmpty() || used.isEmpty()) throw new IOException("LLM answered without using the tools");
                return new Answer(text, used);
            }
            // Send back only the standard fields; some models add others that the API then rejects.
            messages.add(Json.obj("role", "assistant", "content", message.path("content").asText(""), "tool_calls", calls));
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                JsonNode args = Json.MAPPER.readTree(call.path("function").path("arguments").asText("{}"));
                used.add(name);
                messages.add(Json.obj("role", "tool", "tool_call_id", call.path("id").asText(),
                        "content", Json.write(tools.call(name, args))));
            }
        }
        throw new IOException("LLM did not finish");
    }
}
