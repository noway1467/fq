package org.feiqlight.android.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

/** 消费双端共用的入站附件批次状态迁移向量，确保 Java 与 C# 输出字节级一致。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class IncomingBatchVectorTest {
    private static String optText(JSONObject object, String key) {
        return object.isNull(key) ? null : object.optString(key, null);
    }

    private static Path vectorsPath() {
        Path dir = Paths.get("").toAbsolutePath().normalize();
        while (dir != null) {
            Path candidate = dir.resolve("tests").resolve("incoming-batch-vectors.json");
            if (Files.isRegularFile(candidate)) return candidate;
            dir = dir.getParent();
        }
        throw new IllegalStateException("未找到共用状态向量 tests/incoming-batch-vectors.json");
    }

    @Test
    public void incomingBatchVectorsMatchCrossPlatformContract() throws Exception {
        LanNode.Message manual = new LanNode.Message();
        manual.outgoing = true;
        SendRetry.MANUAL.set(manual, "请重新选择设备");
        assertTrue(manual.copy().canRetry());
        assertEquals(SendRetry.MANUAL, SendRetry.persisted(0, LanNode.Message.STOPPED_TEXT));
        SendRetry.STOPPED.set(manual, "发送失败");
        assertFalse(manual.canRetry());
        String raw = new String(Files.readAllBytes(vectorsPath()), StandardCharsets.UTF_8);
        JSONObject root = new JSONObject(raw);
        JSONArray retry = root.getJSONArray("retryPolicies");
        for (int i = 0; i < retry.length(); i++) {
            JSONObject test = retry.getJSONObject(i);
            int code = test.getInt("code");
            String label = test.getString("label");
            boolean enabled = test.getBoolean("enabled");
            boolean actual;
            if (test.getString("kind").equals("receive")) actual = ReceiveRetry.persisted(code, label).eligible(enabled);
            else {
                SendRetry state = SendRetry.persisted(code, label);
                actual = state == SendRetry.RETRYABLE || enabled && state == SendRetry.LEGACY_IDENTITY;
            }
            assertEquals(label, test.getBoolean("expected"), actual);
        }
        assertEquals("向量版本", 1, root.getInt("version"));

        JSONArray transitions = root.getJSONArray("transitions");
        assertTrue(transitions.length() >= 10);
        for (int i = 0; i < transitions.length(); i++) {
            JSONObject test = transitions.getJSONObject(i);
            boolean actual = IncomingBatchState.canTransitionTransfer(
                    test.getBoolean("outgoing"),
                    optText(test, "prior"),
                    optText(test, "next"));
            assertEquals(test.getString("name"), test.getBoolean("expected"), actual);
        }

        JSONArray resolved = root.getJSONArray("resolveIncoming");
        assertTrue(resolved.length() >= 6);
        for (int i = 0; i < resolved.length(); i++) {
            JSONObject test = resolved.getJSONObject(i);
            String actual = IncomingBatchState.resolveIncomingState(
                    optText(test, "savedState"),
                    test.getBoolean("canceled"),
                    optText(test, "messageState"));
            assertEquals(test.getString("name"), optText(test, "expected"), actual);
        }

        JSONArray summaries = root.getJSONArray("summaries");
        for (int i = 0; i < summaries.length(); i++) {
            JSONObject test = summaries.getJSONObject(i);
            String actual = IncomingBatchState.formatBatchSummary(
                    test.getInt("total"),
                    test.getInt("saved"),
                    test.getInt("deleted"),
                    test.getInt("refused"),
                    test.getInt("canceled"));
            assertEquals(test.getString("name"), test.getString("expected"), actual);
        }

        JSONArray batches = root.getJSONArray("batches");
        assertTrue(batches.length() >= 8);
        for (int i = 0; i < batches.length(); i++) {
            JSONObject test = batches.getJSONObject(i);
            String name = test.getString("name");
            JSONArray rawItems = test.getJSONArray("items");
            List<IncomingBatchState.ItemInput> inputs = new ArrayList<>(rawItems.length());
            for (int j = 0; j < rawItems.length(); j++) {
                JSONObject item = rawItems.getJSONObject(j);
                inputs.add(new IncomingBatchState.ItemInput(
                        item.getInt("id"),
                        optText(item, "priorState"),
                        item.getBoolean("savedOnDisk"),
                        item.getBoolean("savedBefore"),
                        item.getBoolean("receiving"),
                        item.getBoolean("derived")));
            }
            Integer selected = test.isNull("selectedFileId") ? null : test.getInt("selectedFileId");
            IncomingBatchState.BatchOutcome actual = IncomingBatchState.apply(
                    optText(test, "messageState"),
                    test.getString("actionState"),
                    selected,
                    inputs);
            JSONObject expected = test.getJSONObject("expected");
            assertEquals(name + ".summaryState", optText(expected, "summaryState"), actual.summaryState);
            assertEquals(name + ".clearFiles", expected.getBoolean("clearFiles"), actual.clearFiles);
            assertEquals(name + ".clearMarker", optText(expected, "clearMarker"), actual.clearMarker);
            assertEquals(name + ".expiredNotice", expected.getBoolean("expiredNotice"), actual.expiredNotice);
            JSONArray expectedItems = expected.getJSONArray("items");
            assertEquals(name + ".items.size", expectedItems.length(), actual.items.size());
            for (int j = 0; j < expectedItems.length(); j++) {
                JSONObject exp = expectedItems.getJSONObject(j);
                IncomingBatchState.ItemOutcome act = actual.items.get(j);
                assertEquals(name + "[" + j + "].id", exp.getInt("id"), act.id);
                assertEquals(name + "[" + j + "].nextState", optText(exp, "nextState"), act.nextState);
                assertEquals(name + "[" + j + "].changed", exp.getBoolean("changed"), act.changed);
                assertEquals(name + "[" + j + "].shouldDiscardPartial",
                        exp.getBoolean("shouldDiscardPartial"), act.shouldDiscardPartial);
                assertEquals(name + "[" + j + "].shouldWrite", exp.getBoolean("shouldWrite"), act.shouldWrite);
            }
        }
    }
}
