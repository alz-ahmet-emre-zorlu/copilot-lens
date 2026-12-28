package io.copilotlens.analyzer;

import io.copilotlens.detector.McpScanner;
import io.copilotlens.parser.CopilotRequest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Effectiveness Score: 0-100 score derived purely from already-collected
 * data, with 5 categories weighted equally at 20 points each.
 *
 * <ul>
 *   <li><b>Prompt Quality</b>: average length of the prompts in VS Code chat
 *       sessions (100+ chars = 20, 50+ = 15, 20+ = 10, else 5).</li>
 *   <li><b>Tool Utilization</b>: tool calls, linear up to 3,000 = 20.</li>
 *   <li><b>Efficiency</b>: share of CLI input tokens served from the prompt
 *       cache, linear up to 90% = 20.</li>
 *   <li><b>MCP Utilization</b>: share of configured MCP servers that were
 *       called at least once, linear.</li>
 *   <li><b>Engagement</b>: active days in the last 30 days, linear up to
 *       20 days = 20.</li>
 * </ul>
 *
 * <p>Pure CPU, no IO.
 */
public class EffectivenessScorer {

    /** One scoring category with label, raw points, max points, and detail. */
    public record CategoryScore(int score, int maxScore, String label, String detail) {}

    /** Aggregate score: total, categories, and tips. */
    public record Score(
            int total,
            int maxTotal,
            CategoryScore promptQuality,
            CategoryScore toolUtilization,
            CategoryScore efficiency,
            CategoryScore mcpUtilization,
            CategoryScore engagement,
            List<String> tips
    ) {}

    private static final int TOOL_CALLS_FOR_FULL_SCORE = 3000;
    private static final double CACHE_HIT_FOR_FULL_SCORE = 0.9;
    private static final int ACTIVE_DAYS_FOR_FULL_SCORE = 20;

    private final LocalDate today;

    public EffectivenessScorer() {
        this(LocalDate.now());
    }

    public EffectivenessScorer(LocalDate today) {
        this.today = today;
    }

    /**
     * Score the given requests. {@code configuredMcps} is the list of MCP
     * server names from {@link McpScanner#configuredNames()}; pass an empty
     * list when none configured.
     */
    public Score score(List<CopilotRequest> requests, List<String> configuredMcps) {
        CategoryScore pq = scorePromptQuality(requests);
        CategoryScore tu = scoreToolUtilization(requests);
        CategoryScore ef = scoreEfficiency(requests);
        CategoryScore mu = scoreMcpUtilization(requests, configuredMcps);
        CategoryScore en = scoreEngagement(requests);

        List<CategoryScore> all = List.of(pq, tu, ef, mu, en);
        int total = 0;
        int max = 0;
        for (CategoryScore c : all) {
            total += c.score();
            max += c.maxScore();
        }
        return new Score(total, max, pq, tu, ef, mu, en, generateTips(pq, tu, ef, mu, en));
    }

    // ---- category scoring ----

    private CategoryScore scorePromptQuality(List<CopilotRequest> requests) {
        long chars = 0;
        int prompts = 0;
        for (CopilotRequest r : requests) {
            // Summaries are generated log text, not something the user typed.
            String text = r.promptText() == null ? "" : r.promptText().strip();
            if (text.isEmpty()) continue;
            chars += text.length();
            prompts++;
        }
        if (prompts == 0) {
            return new CategoryScore(10, 20, "Prompt Quality", "no prompt text (neutral)");
        }
        long avg = Math.round((double) chars / prompts);
        int score = avg >= 100 ? 20 : avg >= 50 ? 15 : avg >= 20 ? 10 : 5;
        return new CategoryScore(score, 20, "Prompt Quality", String.format(Locale.ROOT,
                "avg %,d chars over %,d chat prompts (100+ = 20)", avg, prompts));
    }

    private CategoryScore scoreToolUtilization(List<CopilotRequest> requests) {
        int calls = 0;
        Set<String> distinct = new HashSet<>();
        for (CopilotRequest r : requests) {
            if (r.toolsUsed() == null) continue;
            calls += r.toolsUsed().size();
            distinct.addAll(r.toolsUsed());
        }
        return new CategoryScore(linear(calls, TOOL_CALLS_FOR_FULL_SCORE), 20, "Tool Utilization",
                String.format(Locale.ROOT, "%,d tool calls, %,d distinct tools (3,000 calls = 20)",
                        calls, distinct.size()));
    }

    private CategoryScore scoreEfficiency(List<CopilotRequest> requests) {
        // Endpoints without prompt caching report 0 cached tokens for every call;
        // counting them would punish the user for the provider.
        Map<String, long[]> byModel = new HashMap<>();
        for (CopilotRequest r : requests) {
            if (r.aggregate() == null || r.inputTokens() == 0) continue;
            long[] t = byModel.computeIfAbsent(String.valueOf(r.model()), k -> new long[2]);
            t[0] += r.inputTokens();
            t[1] += r.aggregate().cacheReadTokens();
        }
        long input = 0;
        long cached = 0;
        for (long[] t : byModel.values()) {
            if (t[1] == 0) continue;
            input += t[0];
            cached += t[1];
        }
        if (input == 0) {
            return new CategoryScore(10, 20, "Efficiency", "no prompt-cache data (neutral)");
        }
        double hit = (double) cached / input;
        return new CategoryScore(linear(hit, CACHE_HIT_FOR_FULL_SCORE), 20, "Efficiency",
                String.format(Locale.ROOT, "%.0f%% of CLI input served from cache (90%% = 20)",
                        100 * hit));
    }

    private CategoryScore scoreMcpUtilization(List<CopilotRequest> requests,
                                              List<String> configuredMcps) {
        if (configuredMcps == null || configuredMcps.isEmpty()) {
            return new CategoryScore(10, 20, "MCP Utilization",
                    "no MCP servers configured (neutral)");
        }
        Map<String, Integer> calls = McpScanner.invocations(requests);
        int used = 0;
        for (String cfg : configuredMcps) {
            if (calls.containsKey(McpScanner.key(cfg))) used++;
        }
        return new CategoryScore(linear(used, configuredMcps.size()), 20, "MCP Utilization",
                "used " + used + " of " + configuredMcps.size() + " configured MCP servers");
    }

    private CategoryScore scoreEngagement(List<CopilotRequest> requests) {
        LocalDate first = today.minusDays(29);
        Set<LocalDate> days = new HashSet<>();
        for (CopilotRequest r : requests) {
            LocalDate day = r.timestamp().toLocalDate();
            if (!day.isBefore(first) && !day.isAfter(today)) days.add(day);
        }
        return new CategoryScore(linear(days.size(), ACTIVE_DAYS_FOR_FULL_SCORE), 20, "Engagement",
                days.size() + " active days in the last 30 (20 days = 20)");
    }

    private static int linear(double value, double full) {
        return (int) Math.round(20 * Math.min(1, value / full));
    }

    // ---- tips generation ----

    private List<String> generateTips(CategoryScore pq, CategoryScore tu, CategoryScore ef,
                                      CategoryScore mu, CategoryScore en) {
        List<String> tips = new ArrayList<>();
        if (pq.score() < 15) {
            tips.add("Add more context, expected behavior and constraints to your prompts.");
        }
        if (tu.score() < 15) {
            tips.add("Let agent mode search, edit and run for you instead of pasting code into chat.");
        }
        if (ef.score() < 15) {
            tips.add("Low cache reuse: continue in the same session and avoid switching models mid-task.");
        }
        if (mu.score() < 15) {
            tips.add("Many configured MCP servers are never called; remove unused ones "
                    + "(see copilot-lens mcp), their tool definitions cost context.");
        }
        if (en.score() < 15) {
            tips.add("Use Copilot more regularly to build momentum.");
        }
        if (tips.isEmpty()) {
            tips.add("Great job! You are using your AI assistant effectively.");
        }
        return tips;
    }
}
