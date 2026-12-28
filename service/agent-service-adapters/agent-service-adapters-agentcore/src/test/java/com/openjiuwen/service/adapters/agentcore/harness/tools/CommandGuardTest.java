/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the command guard.
 *
 * <p>Each wrapping form is exercised on both sides: a nested command the hard refusal names is refused, and a
 * nested command it does not name is not. The bounds are tested at the last value that passes and the first that
 * is refused.
 */
class CommandGuardTest {
    private static final String PRIVILEGE = "privilege escalation commands are disabled";
    private static final String SYSTEM_CONTROL = "system service and mount control commands are disabled";
    private static final String DESTRUCTIVE = "destructive host commands are disabled";
    private static final String UNREADABLE = CommandGuard.REASON_PREFIX + "a wrapping form could not be read";

    @Test
    void wrappedPrivilegeCommandIsRefused() {
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c 'sudo id'"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c sudo id"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo $(sudo id)"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo `sudo id`"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash <(sudo id)"));
    }

    @Test
    void wrappedSystemCommandIsRefused() {
        String reason = CommandGuard.prohibitedReason("bash -c 'systemctl stop nginx'");
        assertEquals(SYSTEM_CONTROL, reason);
        reason = CommandGuard.prohibitedReason("bash -c \"rm -rf / --no-preserve-root\"");
        assertEquals(DESTRUCTIVE, reason);
    }

    @Test
    void wrappedCommandInDoubleQuotesIsAlsoRead() {
        // In bash a double quote does not suppress a substitution; only a single quote does.
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo \"$(sudo id)\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo \"`sudo id`\""));
    }

    @Test
    void wrappedCommandInSingleQuotesIsNotACommand() {
        // A single-quoted substitution is literal text the shell never runs.
        assertEquals("", CommandGuard.prohibitedReason("echo '$(sudo id)'"));
        assertEquals("", CommandGuard.prohibitedReason("echo '`sudo id`'"));
    }

    @Test
    void legallyNestedWrappersAreReadThrough() {
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"bash -c 'sudo id'\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"bash -c 'bash -c \\\"sudo id\\\"'\""));
    }

    @Test
    void encodedPowerShellPayloadIsDecodedAndRefused() {
        String reason = CommandGuard.prohibitedReason(
                "powershell -EncodedCommand " + encoded("sudo id"));
        assertEquals(PRIVILEGE, reason);
    }

    @Test
    void encodedPowerShellAbbreviationIsDecodedAndRefused() {
        // PowerShell accepts any unambiguous prefix of a parameter name; the reference only knows the full name.
        String reason = CommandGuard.prohibitedReason("pwsh -enc " + encoded("sudo id"));
        assertEquals(PRIVILEGE, reason);
    }

    @Test
    void encodedPowerShellPayloadWithoutForbiddenCommandIsNotRefused() {
        String reason = CommandGuard.prohibitedReason(
                "powershell -EncodedCommand " + encoded("Get-Date"));
        assertEquals("", reason);
    }

    @Test
    void unbalancedQuoteIsRefusedAsUnreadable() {
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("bash -c \"sudo id"));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("bash -c 'sudo id"));
    }

    @Test
    void unbalancedSubstitutionIsRefusedAsUnreadable() {
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("echo $(sudo id"));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("echo `sudo id"));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("bash <(sudo id"));
    }

    @Test
    void undecodableOrMissingEncodedPayloadIsRefusedAsUnreadable() {
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("powershell -enc @@@not-base64@@@"));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("powershell -enc"));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason("powershell -enc " + encoded("")));
    }

    @Test
    void nestingBeyondTheLimitIsRefusedAsUnreadable() {
        String seven = nestedWrappers(CommandGuard.MAX_NESTING - 1);
        String eight = nestedWrappers(CommandGuard.MAX_NESTING);
        String nine = nestedWrappers(CommandGuard.MAX_NESTING + 1);
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason(seven));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason(eight));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason(nine));
    }

    @Test
    void nestedCommandsBeyondTheLimitAreRefusedAsUnreadable() {
        // The outer command counts, so 63 siblings are the last count that passes and 64 the first that is refused.
        String last = siblings(CommandGuard.MAX_NESTED_COMMANDS - 1);
        String first = siblings(CommandGuard.MAX_NESTED_COMMANDS);
        assertEquals("", CommandGuard.prohibitedReason(last));
        assertEquals(UNREADABLE, CommandGuard.prohibitedReason(first));
    }

    @Test
    void harmlessWrappedCommandsAreNotRefused() {
        for (String command : List.of("bash -c \"ls\"", "bash -c ls", "bash -c 'git status'",
                "git commit -m \"fix: $(whoami) typo\"", "echo \"text (in parentheses)\"", "ls -la")) {
            assertEquals("", CommandGuard.prohibitedReason(command), command);
        }
    }

    @Test
    void variableHoldingACommandIsLeftToThePolicy() {
        // A value built at run time cannot be read by a static check; the guard does not refuse it.
        assertEquals("", CommandGuard.prohibitedReason("cmd=\"sudo id\"; bash -c \"$cmd\""));
    }

    @Test
    void portedPowerShellFormsAreRefused() {
        assertEquals("Invoke-Expression is disabled",
                CommandGuard.prohibitedReason("powershell -c \"iex (Get-Content x)\""));
        assertEquals("[scriptblock]::Create is disabled",
                CommandGuard.prohibitedReason("powershell -c \"[scriptblock]::Create('x')\""));
        assertEquals("the PowerShell call operator & is disabled",
                CommandGuard.prohibitedReason("powershell -c \"& { Get-Date }\""));
        assertEquals("the PowerShell call operator & is disabled",
                CommandGuard.prohibitedReason("& \"./script.ps1\""));
        // A trailing ampersand runs a command in the background in bash; it is not the PowerShell operator.
        assertEquals("", CommandGuard.prohibitedReason("sleep 10 &"));
        assertEquals("", CommandGuard.prohibitedReason("make build & make test"));
        assertEquals("a PowerShell payload routed through a bash entry point is disabled",
                CommandGuard.prohibitedReason("bash -c \"powershell -c Get-Date\""));
    }

    @Test
    void expandListsOuterCommandFirstThenNested() {
        List<String> expanded = CommandGuard.expand("bash -c \"sudo id\"");
        assertNotNull(expanded);
        assertEquals(List.of("bash -c \"sudo id\"", "sudo id"), expanded);
    }

    @Test
    void expandReturnsEmptyForBlankAndNullForUnreadable() {
        assertEquals(List.of(), CommandGuard.expand(null));
        assertEquals(List.of(), CommandGuard.expand("   "));
        assertNull(CommandGuard.expand("bash -c \"sudo id"));
    }

    @Test
    void nullCommandIsLeftToTheClassifier() {
        // The guard does not judge an empty command; the classifier reports it as required.
        assertEquals("command is required", CommandGuard.prohibitedReason(null));
    }

    @Test
    void hardRulesAreAppliedToEveryNestedCommand() {
        List<String> seen = new java.util.ArrayList<>();
        CommandGuard.prohibitedReason("bash -c \"ls\"; echo $(id)", nested -> {
            seen.add(nested);
            return "";
        });
        assertEquals(List.of("bash -c \"ls\"; echo $(id)", "ls", "id"), seen);
    }

    @Test
    void outerCommandIsJudgedBeforeNestedCommands() {
        // The outer text still reaches the classifier first, so an unwrapped refusal keeps its rule.
        assertEquals(DESTRUCTIVE, CommandGuard.prohibitedReason("rm -rf / --no-preserve-root; bash -c \"ls\""));
    }

    @Test
    void reasonPrefixDistinguishesGuardRefusals() {
        String reason = CommandGuard.prohibitedReason("bash -c \"sudo id");
        assertTrue(reason.startsWith(CommandGuard.REASON_PREFIX));
    }

    private static String encoded(String script) {
        byte[] bytes = script.getBytes(StandardCharsets.UTF_16LE);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Wraps a privilege command in the given number of {@code bash -c} layers. Each layer double-quotes its
     * payload and escapes the double quotes the payload already holds, which is how a model writes deep nesting.
     */
    private static String nestedWrappers(int layers) {
        String text = "sudo id";
        for (int i = 0; i < layers; i++) {
            text = "bash -c \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return text;
    }

    private static String siblings(int count) {
        StringBuilder text = new StringBuilder("echo");
        for (int i = 0; i < count; i++) {
            text.append(" $(id)");
        }
        return text.toString();
    }
}
