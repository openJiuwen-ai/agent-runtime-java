/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateEditOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Port of the outbound catalog cases of tests/unit_tests/manager/test_a2a_template_routers.py and
 * test_a2a_permissions_and_boundaries.py, run against {@link A2AOutboundTemplateService} (the Python tests go
 * through the router; routing and auth belong to the router package).
 *
 * <p>The Python {@code fake_discovery} fixture patches {@code fetch_agent_card}; here {@link A2aDiscovery} is
 * subclassed. Gateway pushes go to a Mockito mock of {@link PushTemplateToGateway}.
 *
 * @since 2026-12-18
 */
class A2aOutboundTemplateTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private PushTemplateToGateway push;
    private Function<String, DiscoveredCard> fetch;
    private A2ADiscoverySettingsService settings;
    private A2aDiscovery discovery;
    private A2AOutboundTemplateService service;
    private final List<Map<String, Object>> updatePayloads = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        handler = ServiceTemplateFixture.newHandler(tmp);
        push = mock(PushTemplateToGateway.class);
        doAnswer(invocation -> {
            updatePayloads.add(new LinkedHashMap<>((Map<String, Object>) invocation.getArgument(3)));
            return null;
        }).when(push).updateTemplateOnReferencingGateways(any(DbHandler.class), anyString(), anyString(), anyMap());
        fetch = A2aOutboundTemplateTest::weatherCard;
        settings = new A2ADiscoverySettingsService(handler);
        discovery = new A2aDiscovery(handler, settings, ServiceTemplateFixture.emptyProvider(Clock.class)) {
            @Override
            public DiscoveredCard fetchAgentCard(String url, String cardPath, boolean allowHttp,
                    boolean allowPrivateNetwork, boolean allowPublicHttp) {
                return fetch.apply(url);
            }

            @Override
            protected InetAddress[] resolve(String hostname) throws UnknownHostException {
                // Python test_dns of test_closing_discovery_switches_disables_http_agents
                String address = "127.0.0.1".equals(hostname) ? "127.0.0.1"
                        : "weather.internal".equals(hostname) ? "192.168.1.10" : "8.8.8.8";
                return new InetAddress[] {InetAddress.getByName(address)};
            }
        };
        service = new A2AOutboundTemplateService(handler, discovery, settings, push);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static DiscoveredCard weatherCard(String url) {
        return new DiscoveredCard(url, A2aDiscovery.DEFAULT_CARD_PATH, url + A2aDiscovery.DEFAULT_CARD_PATH,
                "sha256:test", map("name", "Weather Agent", "version", "1.0", "securityRequirements", List.of()),
                Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                        "url", "https://agents.example.com/a2a"));
    }

    private static DiscoveredCard ownInterfaceCard(String url) {
        String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return new DiscoveredCard(url, A2aDiscovery.DEFAULT_CARD_PATH, base + A2aDiscovery.DEFAULT_CARD_PATH,
                "sha256:" + url, map("name", url),
                Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0", "url", base + "/a2a"));
    }

    private static A2AOutboundTemplateCreateBody body(String discoveryId, String credential) {
        return A2AOutboundTemplateCreateBody.modelValidate(map("discovery_id", discoveryId,
                "template_name", "Weather Agent", "description", "Managed outbound agent", "credential", credential,
                "connect_timeout_seconds", 5, "sync_wait_seconds", 30));
    }

    private Map<String, Object> createAgent(String url) {
        String discoveryId = (String) discovery.createCandidate(url, null).get("discovery_id");
        return A2aOutboundTemplate.dump(service.create(body(discoveryId, "secret-token")));
    }

    private Map<String, Object> get(String templateId) {
        return A2aOutboundTemplate.dump(service.get(templateId).orElseThrow());
    }

    private Map<String, Object> patch(String templateId, Map<String, Object> fields) {
        return A2aOutboundTemplate.dump(service.update(templateId,
                A2AOutboundTemplateUpdateBody.modelValidate(fields)).orElseThrow());
    }

    private String editCredential(String templateId) {
        A2AOutboundTemplateEditOut edit = service.getForEdit(templateId).orElseThrow();
        return (String) A2aOutboundTemplate.dump(edit).get("credential");
    }

    @Test
    void create_withCredential_maskedInOutputAndEditableExplicitly() {
        // Given
        Map<String, Object> created = createAgent("https://agents.example.com");
        String templateId = (String) created.get("template_id");

        // Then: the credential is never echoed, only flagged
        assertThat(created.get("credential_configured")).isEqualTo(true);
        assertThat(created).doesNotContainKey("credential");
        assertThat(created.get("card_revision")).isEqualTo(1);
        assertThat(get(templateId)).doesNotContainKey("credential");
        assertThat(editCredential(templateId)).isEqualTo("secret-token");
        verify(push).syncNewA2aOutboundToGateways(handler, templateId);
        Map<String, Object> row = handler.get("a2a_outbound_template", Map.of("template_id", templateId))
                .orElseThrow();
        assertThat(row.get("registration_key")).isEqualTo(
                "sha256:ed399369543228f0b72b5172e451044056fe1550e7a42ecfe3f4a144818cc783");

        // When an empty credential is sent it is kept
        Map<String, Object> kept = patch(templateId, map("credential", ""));
        assertThat(kept.get("credential_configured")).isEqualTo(true);
        assertThat(editCredential(templateId)).isEqualTo("secret-token");
        assertThat(updatePayloads).isEmpty();

        // When replaced
        Map<String, Object> replaced = patch(templateId, map("credential", "replacement"));
        assertThat(replaced.get("credential_configured")).isEqualTo(true);
        assertThat(editCredential(templateId)).isEqualTo("replacement");
        assertThat(updatePayloads.get(0).get("credential"))
                .isEqualTo(Map.of("operation", "replace", "value", "replacement"));
        assertThat(updatePayloads.get(0)).doesNotContainKeys("template_id", "id", "created_at",
                "credential_configured", "pending_revision", "last_checked_at", "last_error_code",
                "last_error_summary");

        // When cleared
        Map<String, Object> cleared = patch(templateId, map("clear_credential", true));
        assertThat(cleared.get("credential_configured")).isEqualTo(false);
        assertThat(editCredential(templateId)).isNull();
        assertThat(updatePayloads.get(1).get("credential")).isEqualTo(Map.of("operation", "clear"));

        // Then delete removes the row and tells the gateways first
        assertThat(service.delete(templateId)).isTrue();
        verify(push).deleteTemplateOnReferencingGateways(handler, "a2a_outbound_templates", templateId);
        assertThat(service.get(templateId)).isEmpty();
    }

    @Test
    void update_enabledFalse_pushedWithCredentialKeep() {
        // Given (test_manager_disable_is_pushed_without_removing_projection, service part)
        String templateId = (String) createAgent("https://m5-agent.example.com").get("template_id");

        // When
        Map<String, Object> out = patch(templateId, map("enabled", false));

        // Then
        assertThat(out.get("enabled")).isEqualTo(false);
        Map<String, Object> payload = updatePayloads.get(0);
        assertThat(payload.get("enabled")).isEqualTo(false);
        assertThat(payload.get("credential")).isEqualTo(Map.of("operation", "keep"));
        assertThat(payload).doesNotContainKeys("user_enabled", "history");
        verify(push, never()).deleteTemplateOnReferencingGateways(any(), anyString(), anyString());
    }

    @Test
    void create_duplicateRegistration_rejectedWithoutConsumingCandidate() {
        // Given
        String firstId = (String) createAgent("https://agents.example.com").get("template_id");
        String discoveryId = (String) discovery.createCandidate("https://agents.example.com", null)
                .get("discovery_id");

        // When / Then
        assertThatThrownBy(() -> service.create(body(discoveryId, "secret-token")))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("AGENT_ALREADY_REGISTERED"))
                .hasMessage("A2A Agent is already registered");

        // When the first registration is deleted, the same candidate can be retried
        service.delete(firstId);
        A2AOutboundTemplateOut retried = service.create(body(discoveryId, "secret-token"));

        // Then
        assertThat(retried.templateName()).isEqualTo("Weather Agent");
    }

    @Test
    void create_sameInterfaceUrlFromOtherSource_alreadyRegistered() {
        // Given: a different source whose card selects the same interface URL
        createAgent("https://agents.example.com");
        String discoveryId = (String) discovery.createCandidate("https://mirror.example.com", null)
                .get("discovery_id");

        // When / Then
        assertThatThrownBy(() -> service.create(body(discoveryId, null)))
                .isInstanceOf(A2ADiscoveryError.class).hasMessage("A2A Agent is already registered");
    }

    @Test
    void create_candidateReused_notFoundOrExpired() {
        // Given
        String discoveryId = (String) discovery.createCandidate("https://agents.example.com", null)
                .get("discovery_id");
        service.create(body(discoveryId, null));

        // When / Then
        assertThatThrownBy(() -> service.create(body(discoveryId, null)))
                .isInstanceOf(A2ADiscoveryError.class).hasMessageContaining("not found or expired");
    }

    @Test
    void refresh_criticalChange_parkedAsPendingUntilAccepted() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");
        fetch = url -> new DiscoveredCard("https://agents.example.com/", A2aDiscovery.DEFAULT_CARD_PATH,
                "https://agents.example.com/.well-known/agent-card.json", "sha256:critical-change",
                map("name", "Weather Agent", "securityRequirements", List.of(map("bearer", List.of()))),
                Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                        "url", "https://agents.example.com/a2a-v2"));

        // When
        Map<String, Object> refreshed = A2aOutboundTemplate.dump(service.refresh(templateId).orElseThrow());

        // Then
        assertThat(refreshed.get("card_revision")).isEqualTo(1);
        assertThat((String) ((Map<?, ?>) ((Map<?, ?>) refreshed.get("pending_revision")).get("selected_interface"))
                .get("url")).endsWith("a2a-v2");
        assertThat(updatePayloads).isEmpty();

        // When accepted
        Map<String, Object> accepted = A2aOutboundTemplate.dump(service.confirmRevision(templateId, true)
                .orElseThrow());

        // Then
        assertThat(accepted.get("card_revision")).isEqualTo(2);
        assertThat(accepted.get("pending_revision")).isNull();
        assertThat((String) ((Map<?, ?>) accepted.get("selected_interface")).get("url")).endsWith("a2a-v2");
        assertThat(updatePayloads).hasSize(1);
        assertThat(updatePayloads.get(0).get("credential")).isEqualTo(Map.of("operation", "keep"));
    }

    @Test
    void refresh_noncriticalChange_appliedWithRevisionBump() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");
        fetch = url -> new DiscoveredCard("https://agents.example.com/", A2aDiscovery.DEFAULT_CARD_PATH,
                "https://agents.example.com/.well-known/agent-card.json", "sha256:description-change",
                map("name", "Weather Agent", "version", "1.0", "securityRequirements", List.of(),
                        "description", "new description"),
                Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                        "url", "https://agents.example.com/a2a"));

        // When
        Map<String, Object> refreshed = A2aOutboundTemplate.dump(service.refresh(templateId).orElseThrow());

        // Then
        assertThat(refreshed.get("card_revision")).isEqualTo(2);
        assertThat(refreshed.get("pending_revision")).isNull();
        assertThat(((Map<?, ?>) refreshed.get("agent_card")).get("description")).isEqualTo("new description");
        assertThat(refreshed.get("last_error_code")).isNull();
        assertThat(updatePayloads).hasSize(1);
    }

    @Test
    void refresh_unchangedCard_revisionKeptButStillPushed() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");

        // When
        Map<String, Object> refreshed = A2aOutboundTemplate.dump(service.refresh(templateId).orElseThrow());

        // Then: same fingerprint, the card is still re-applied and pushed (agent_card is in the updates)
        assertThat(refreshed.get("card_revision")).isEqualTo(1);
        assertThat(updatePayloads).hasSize(1);
    }

    @Test
    void refresh_fetchFailure_raisedAndPersistedOnRow() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");
        fetch = url -> {
            throw new A2ADiscoveryError("CARD_FETCH_FAILED", "Agent Card request failed");
        };

        // When / Then
        assertThatThrownBy(() -> service.refresh(templateId))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("CARD_FETCH_FAILED"));
        Map<String, Object> detail = get(templateId);
        assertThat(detail.get("last_error_code")).isEqualTo("CARD_FETCH_FAILED");
        assertThat(detail.get("last_error_summary")).isEqualTo("Agent Card request failed");
        assertThat(service.refresh("missing")).isEmpty();
    }

    @Test
    void confirmRevision_reject_keepsConfirmedCard() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");
        fetch = url -> new DiscoveredCard("https://agents.example.com/", A2aDiscovery.DEFAULT_CARD_PATH,
                "https://agents.example.com/.well-known/agent-card.json", "sha256:pending",
                map("name", "Weather Agent", "securityRequirements", List.of()),
                Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                        "url", "https://agents.example.com/new-endpoint"));
        service.refresh(templateId);

        // When
        Map<String, Object> rejected = A2aOutboundTemplate.dump(service.confirmRevision(templateId, false)
                .orElseThrow());

        // Then
        assertThat(rejected.get("pending_revision")).isNull();
        assertThat(rejected.get("card_revision")).isEqualTo(1);
        assertThat((String) ((Map<?, ?>) rejected.get("selected_interface")).get("url")).endsWith("/a2a");
        assertThat(updatePayloads).isEmpty();
        assertThatThrownBy(() -> service.confirmRevision(templateId, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("no pending A2A Agent Card revision");
    }

    @Test
    void disableDisallowed_closedSwitches_disablesHttpLoopbackAndPrivateAgents() {
        // Given: agents created while every switch was open
        fetch = A2aOutboundTemplateTest::ownInterfaceCard;
        String httpAgent = (String) createAgent("http://agents.example.com").get("template_id");
        String loopbackAgent = (String) createAgent("http://127.0.0.1:19110").get("template_id");
        String privateAgent = (String) createAgent("https://weather.internal:19110").get("template_id");
        String httpsAgent = (String) createAgent("https://secure-agents.example.com").get("template_id");

        // When
        int disabled = service.disableDisallowed(new A2ADiscoverySettingsBody(false, false, false));

        // Then
        assertThat(disabled).isEqualTo(3);
        for (String id : List.of(httpAgent, loopbackAgent, privateAgent)) {
            Map<String, Object> row = get(id);
            assertThat(row.get("enabled")).isEqualTo(false);
            assertThat(row.get("last_error_code")).isEqualTo("DISCOVERY_BLOCKED");
            assertThat(row.get("last_error_summary")).isEqualTo("disabled by discovery network settings");
        }
        assertThat(get(httpsAgent).get("enabled")).isEqualTo(true);
        assertThat(updatePayloads).hasSize(3)
                .allSatisfy(payload -> assertThat(payload.get("credential")).isEqualTo(Map.of("operation", "keep")));
    }

    @Test
    void disableDisallowed_pushFailure_remainingStillPushedThenFirstErrorRaised() {
        // Given
        fetch = A2aOutboundTemplateTest::ownInterfaceCard;
        createAgent("http://a.example.com");
        createAgent("http://b.example.com");
        List<String> attempted = new ArrayList<>();
        doAnswer(invocation -> {
            attempted.add(invocation.getArgument(2));
            throw new IllegalStateException("push failed " + attempted.size());
        }).when(push).updateTemplateOnReferencingGateways(any(DbHandler.class), anyString(), anyString(), anyMap());

        // When / Then
        assertThatThrownBy(() -> service.disableDisallowed(new A2ADiscoverySettingsBody(false, false, false)))
                .hasMessage("push failed 1");
        assertThat(attempted).hasSize(2);
    }

    private String insertPolicy(String policyId, String mode, List<String> members) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("policy_id", policyId);
        row.put("policy_name", policyId);
        row.put("mode", mode);
        row.put("member_template_ids", members);
        row.put("enabled", true);
        row.put("created_at", Utils.utcNow());
        row.put("updated_at", Utils.utcNow());
        handler.create("a2a_access_policy_template", row);
        return policyId;
    }

    private void insertAgentTemplate(String templateId, String policyId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", templateId);
        row.put("template_ref", Map.of("a2a_access_policy", List.of(policyId)));
        row.put("enabled", true);
        row.put("created_at", Utils.utcNow());
        row.put("updated_at", Utils.utcNow());
        handler.create("agent_template", row);
    }

    @Test
    void referenceCount_allowlistAndDenylistPolicies_countEffectiveAgents() {
        // Given: two outbound agents, an allowlist with the first and an empty denylist
        fetch = A2aOutboundTemplateTest::ownInterfaceCard;
        String first = (String) createAgent("https://first.example.com").get("template_id");
        String second = (String) createAgent("https://second.example.com").get("template_id");
        insertPolicy("allow-first", "allowlist", List.of(first));
        insertPolicy("deny-none", "denylist", List.of());
        insertPolicy("deny-first", "denylist", List.of(first));
        insertAgentTemplate("agent-a", "allow-first");
        insertAgentTemplate("agent-b", "deny-none");
        insertAgentTemplate("agent-c", "deny-first");

        // When
        Map<String, Object> firstOut = get(first);
        Map<String, Object> secondOut = get(second);

        // Then: first = allowlist + empty denylist; second = both denylists
        assertThat(firstOut.get("reference_count")).isEqualTo(2);
        assertThat(secondOut.get("reference_count")).isEqualTo(2);
    }

    @Test
    void delete_memberOfAccessPolicy_rejected() {
        // Given
        String templateId = (String) createAgent("https://agents.example.com").get("template_id");
        insertPolicy("p1", "allowlist", List.of(templateId));

        // When / Then
        assertThatThrownBy(() -> service.delete(templateId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("a2a outbound template is referenced by an access policy");
        verify(push, never()).deleteTemplateOnReferencingGateways(any(), anyString(), eq(templateId));
        assertThat(service.delete("missing")).isFalse();
    }

    @Test
    void listTemplates_searchAndPaging_filtersInMemory() {
        // Given
        fetch = A2aOutboundTemplateTest::ownInterfaceCard;
        createAgent("https://alpha.example.com");
        createAgent("https://beta.example.com");
        createAgent("https://gamma.example.com");

        // When
        Map<String, Object> searched = service.listTemplates(A2AOutboundTemplateListQuery.modelValidate(
                map("search", "BETA", "page", 1, "page_size", 10)));
        Map<String, Object> paged = service.listTemplates(A2AOutboundTemplateListQuery.modelValidate(
                map("page", 2, "page_size", 2, "sort_by", "source_url", "sort_order", "asc")));

        // Then
        assertThat(searched.get("total")).isEqualTo(1L);
        assertThat(((List<?>) searched.get("items"))).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) searched.get("items")).get(0)).get("source_url"))
                .isEqualTo("https://beta.example.com");
        assertThat(paged.get("total")).isEqualTo(3L);
        assertThat(paged.get("page")).isEqualTo(2);
        assertThat(((List<?>) paged.get("items"))).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) paged.get("items")).get(0)).get("source_url"))
                .isEqualTo("https://gamma.example.com");
    }

    @Test
    void rowToSync_credentialStates_replaceOrClearOperation() {
        // Given
        Map<String, Object> row = map("id", 1, "template_id", "t", "template_name", "n", "credential", "tok",
                "pending_revision", null, "created_at", null, "updated_at", null);

        // When
        Map<String, Object> withCredential = A2aOutboundTemplate.rowToSync(row);
        row.put("credential", "");
        Map<String, Object> withoutCredential = A2aOutboundTemplate.rowToSync(row);

        // Then
        assertThat(withCredential.get("credential")).isEqualTo(Map.of("operation", "replace", "value", "tok"));
        assertThat(withCredential).containsKey("template_id").doesNotContainKeys("id", "created_at",
                "credential_configured", "pending_revision");
        assertThat(withoutCredential.get("credential")).isEqualTo(Map.of("operation", "clear"));
        assertThat(A2aOutboundTemplate.rowToUpdateSync(row, "replace")).doesNotContainKey("template_id");
    }

    @Test
    void memberTemplateIds_jsonTextOrDirtyValue_parsedOrEmpty() {
        // Given / When / Then
        assertThat(A2aOutboundTemplate.memberTemplateIds(map("member_template_ids", "[\"a\", 2]")))
                .containsExactly("a", "2");
        assertThat(A2aOutboundTemplate.memberTemplateIds(map("member_template_ids", "not json"))).isEmpty();
        assertThat(A2aOutboundTemplate.memberTemplateIds(map("member_template_ids", Map.of()))).isEmpty();
        assertThat(A2aOutboundTemplate.memberTemplateIds(map())).isEmpty();
    }
}
