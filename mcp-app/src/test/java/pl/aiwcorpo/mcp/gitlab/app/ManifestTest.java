package pl.aiwcorpo.mcp.gitlab.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import pl.aiwcorpo.mcp.manifest.DefinitionHash;
import pl.aiwcorpo.mcp.manifest.ManifestRules;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The C6 manifest at {@code GET /.well-known/mcp-manifest} (C14, a service token of the purpose {@code manifest}): it passes the schema and rules the gateway applies at registration, and
 * its tool definitions are exactly what {@code tools/list} publishes, so the {@code definitionHash} the gateway pins is
 * the one of the tools clients see. The starter checks the same at startup outside dev; this keeps it from being
 * switched off unnoticed.
 */
class ManifestTest extends ServerTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();

    private HttpResponse<String> get(String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET();
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String body, Map<String, String> headers, String session) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + ENDPOINT))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        if (session != null) {
            request.header("Mcp-Session-Id", session);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode manifest() throws Exception {
        HttpResponse<String> response = get("/.well-known/mcp-manifest", java.util.Map.of());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private List<JsonNode> listedTools() throws Exception {
        HttpResponse<String> initialize = post("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                "capabilities":{},"clientInfo":{"name":"manifest-test","version":"1"}}}""",
                GATEWAY.user().mint().headers(), null);
        assertThat(initialize.statusCode()).isEqualTo(200);
        String session = initialize.headers().firstValue("Mcp-Session-Id").orElseThrow();
        post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", GATEWAY.user().mint().headers(), session);
        String body = post("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}", GATEWAY.user().mint().headers(), session).body();
        int data = body.indexOf("data:");
        JsonNode message = JSON.readTree(data >= 0 ? body.substring(data + 5).strip() : body);
        List<JsonNode> tools = new ArrayList<>();
        message.at("/result/tools").forEach(tools::add);
        return tools;
    }

    /** The version in the parent pom, which is what the manifest must carry (the surefire working directory is mcp-app). */
    private static String projectVersion() throws java.io.IOException {
        String pom = java.nio.file.Files.readString(java.nio.file.Path.of("..", "pom.xml"));
        java.util.regex.Matcher version = java.util.regex.Pattern
                .compile("<artifactId>mcp-gitlab-parent</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        assertThat(version.find()).as("version in the parent pom").isTrue();
        return version.group(1);
    }

    private static JsonNode withoutHash(JsonNode tools) {
        JsonNode copy = tools.deepCopy();
        copy.forEach(tool -> ((tools.jackson.databind.node.ObjectNode) tool).remove("definitionHash"));
        return copy;
    }

    @Test
    void theManifestSaysItWasBuiltOnContracts9SoTheGatewayEmitsTheNewClaims() throws Exception {
        JsonNode manifest = manifest();

        assertThat(manifest.path("contractsVersion").asString()).isEqualTo("9.0.0");
        assertThat(JSON.readTree(ManifestExport.manifest()).path("contractsVersion").asString()).as("the file registered at the gateway").isEqualTo("9.0.0");
        assertThat(manifest.has("prompts")).as("a server has no prompts until the starter wraps them").isFalse();
        assertThat(manifest.has("resources")).isFalse();
        assertThat(manifest.has("resourceTemplates")).isFalse();
    }

    @Test
    void theBuildManifestHasTheToolsTheServerPublishes() throws Exception {
        JsonNode exported = JSON.readTree(ManifestExport.manifest());
        JsonNode served = manifest();

        // The hash covers the accepted credential types. The tests run with the types they configure, the production
        // configuration of a system may list others; the hashes are comparable only when the lists are equal.
        boolean sameTypes = exported.at("/credential/acceptedTypes").equals(served.at("/credential/acceptedTypes"));
        if (sameTypes) {
            assertThat(exported.get("tools")).as("same definitions and definitionHash as tools/list").isEqualTo(served.get("tools"));
        } else {
            assertThat(withoutHash(exported.get("tools"))).as("same definitions as tools/list").isEqualTo(withoutHash(served.get("tools")));
        }
        // The served manifest carries the version the tests configure; the file of the build must carry the one of the project.
        assertThat(exported.get("version").asString()).as("version in the build manifest").isEqualTo(projectVersion());
        assertThat(exported.get("resourceTypes")).isEqualTo(served.get("resourceTypes"));
        assertThat(exported.get("serverId")).isEqualTo(served.get("serverId"));
        assertThat(exported.has("environment")).as("outside devstack the field is absent").isFalse();
        assertThat(exported.at("/credential/acceptedTypes")).extracting(JsonNode::asString)
                .containsExactly("user-oauth", "user-secret");
        assertThat(ManifestRules.violations(exported.toString())).isEmpty();
        assertThat(exported.get("tools")).hasSize(ToolCatalog.TOOLS.size());
    }

    @Test
    void theManifestCarriesThePoliciesAndTheDeclarationsOfTheJarWithTheirHash() throws Exception {
        JsonNode manifest = manifest();

        assertThat(manifest.at("/policies/namespace").asString()).isEqualTo("GitLab");
        assertThat(manifest.at("/policies/files").findValuesAsString("name"))
                .containsExactly("read.cedar", "restricted.cedar", "update.cedar");
        assertThat(manifest.get("policiesHash").asString()).startsWith("sha256:");
        List<String> declared = new ArrayList<>();
        manifest.get("resourceTypes").forEach(type -> declared.add(type.get("type").asString()));
        assertThat(declared).containsExactlyInAnyOrder("GitLab::Group", "GitLab::Project");
        JsonNode project = manifest.get("resourceTypes").valueStream()
                .filter(type -> "GitLab::Project".equals(type.get("type").asString())).findFirst().orElseThrow();
        assertThat(project.get("parent").asString()).isEqualTo("GitLab::Group");
        assertThat(project.get("parentAttribute").asString()).isEqualTo("group");
    }

    @Test
    void theManifestPassesTheRulesOfTheGateway() throws Exception {
        JsonNode manifest = manifest();

        assertThat(ManifestRules.violations(manifest.toString())).isEmpty();
        assertThat(manifest.get("serverId").asString()).isEqualTo(SERVER_ID);
        assertThat(manifest.get("system").asString()).isEqualTo(SYSTEM);
    }

    @Test
    void theDefinitionsAreExactlyWhatToolsListPublishesSoTheHashesAgree() throws Exception {
        JsonNode manifest = manifest();
        List<JsonNode> listed = listedTools();

        assertThat(listed).hasSameSizeAs(manifest.get("tools")).hasSize(ToolCatalog.TOOLS.size());
        for (JsonNode tool : manifest.get("tools")) {
            String name = tool.get("name").asString();
            JsonNode published = listed.stream().filter(t -> t.get("name").asString().equals(name)).findFirst().orElseThrow();
            assertThat(tool.get("definition")).as(name).isEqualTo(published);
            assertThat(DefinitionHash.ofManifestTool(manifest.toString(), name)).as(name)
                    .isEqualTo(tool.get("definitionHash").asString());
        }
    }

    @Test
    void everyToolHasATitleAndAClosedInputSchema() throws Exception {
        for (JsonNode tool : manifest().get("tools")) {
            assertThat(tool.at("/definition/title").asString()).isNotBlank();
            assertThat(tool.at("/definition/inputSchema/additionalProperties").asBoolean(true)).isFalse();
        }
    }

    @Test
    void theResourceRefsAndRisksAreDeclared() throws Exception {
        JsonNode tools = manifest().get("tools");
        assertThat(tools).extracting(tool -> tool.get("name").asString()).containsExactlyInAnyOrderElementsOf(ToolCatalog.TOOLS.keySet());
        for (JsonNode tool : tools) {
            String name = tool.get("name").asString();
            ToolCatalog.Entry expected = ToolCatalog.TOOLS.get(name);
            if (expected.argument() == null) {
                assertThat(tool.get("resourceRefs")).as(name + " takes no resource").isEmpty();
            } else {
                assertThat(tool.get("resourceRefs")).as(name).hasSize(1);
                assertThat(tool.at("/resourceRefs/0/argument").asString()).as(name).isEqualTo(expected.argument());
                assertThat(tool.at("/resourceRefs/0/type").asString()).as(name).isEqualTo(expected.type());
            }
            assertThat(tool.get("risk").asString()).as(name).isEqualTo(expected.risk());
            assertThat(tool.get("action").asString()).as(name).isEqualTo(expected.risk().equals("UPDATE") ? "update" : "read");
        }
    }

    @Test
    void mergeAndApproveAreUpdateNotDestructive() throws Exception {
        for (JsonNode tool : manifest().get("tools")) {
            String name = tool.get("name").asString();
            if (name.equals("merge_merge_request") || name.equals("approve_merge_request")) {
                assertThat(tool.get("risk").asString()).as(name).isEqualTo("UPDATE");
            }
            assertThat(tool.get("risk").asString()).as(name + " is never DESTRUCTIVE: nothing is deleted").isNotEqualTo("DESTRUCTIVE");
        }
    }

    @Test
    void theManifestIsServedWithoutAuthentication() throws Exception {
        String path = "/.well-known/mcp-manifest";
        assertThat(get(path, Map.of()).statusCode()).isEqualTo(200);
        assertThat(get(path, Map.of("Authorization", "Bearer not-a-jwt")).statusCode()).as("a header that arrives is ignored").isEqualTo(200);
        assertThat(get("/mcp-manifest", Map.of()).statusCode()).as("every other path still needs a token").isEqualTo(401);
    }
}
