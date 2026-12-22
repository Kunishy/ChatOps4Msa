package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;

import java.util.*;

/**
 * Aggregate Design Canvas (adapted from DDD Crew, https://github.com/ddd-crew/aggregate-design-canvas, CC BY-SA 4.0)
 * as pure functions: what of the wall belongs to one Aggregate, the checks the canvas authors suggest, the
 * Discord text and buttons, the Markdown export and where everything goes in the frame. No Discord, no Miro.
 */
public final class AggregateCanvases {

    private AggregateCanvases() {
    }

    /** Title of the frames the bot draws canvases in; the board reader skips the sticky copies in them. */
    public static final String FRAME_PREFIX = ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.CANVAS_FRAME;

    public static final String CREDIT = "改編自 DDD Crew 的 Aggregate Design Canvas（github.com/ddd-crew/aggregate-design-canvas），CC BY-SA 4.0";

    /** A command without a connector to an event counts as creating it when it sits just left of it. */
    static final double PAIR_DX = 450, PAIR_DY = 220;
    /** Policies, Hot Spots, people, read models and systems this close to the Aggregate's stickies are its context. */
    static final double NEAR = 350;
    static final int MAX_CONTEXT = 20, MAX_NAMED = 3;

    static final Set<StickyType> CONTEXT_TYPES = EnumSet.of(StickyType.POLICY, StickyType.HOTSPOT, StickyType.ACTOR,
            StickyType.READ_MODEL, StickyType.EXTERNAL);

    // =====================================================================
    // the wall around one Aggregate
    // =====================================================================

    /**
     * The Aggregate's events (time order), the commands creating them (from connectors; by position when an
     * event has none), the stickies around them, and what the board itself shows is missing or crossing.
     */
    public record Wall(List<Sticky> events, List<Sticky> commands, List<CommandEvents> pairs, List<Sticky> context,
                       Map<String, List<String>> linked, List<String> warnings) {

        public StormLlm.CanvasInput input(Group g, List<String> others) {
            Map<String, List<String>> creates = new LinkedHashMap<>();
            for (CommandEvents p : pairs) creates.put(p.commandId, p.eventIds);
            return new StormLlm.CanvasInput(g.name, g.reason, events, commands, creates, context, linked, others);
        }
    }

    public static boolean accepted(Group g) {
        return "ACCEPTED".equals(g.status) || "MODIFIED".equals(g.status);
    }

    public static Wall wall(Group g, BoardSnapshot snap, List<Group> groups) {
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        Map<String, Set<String>> adj = new HashMap<>();
        for (Link l : snap.links()) {
            adj.computeIfAbsent(l.fromId, k -> new LinkedHashSet<>()).add(l.toId);
            adj.computeIfAbsent(l.toId, k -> new LinkedHashSet<>()).add(l.fromId);
        }
        List<Sticky> events = StormRules.byX(g.stickyIds.stream().map(byId::get)
                .filter(x -> x != null && x.type == StickyType.EVENT).toList());
        Set<String> mine = new HashSet<>();
        events.forEach(e -> mine.add(e.id));
        List<Sticky> allCommands = snap.ofType(StickyType.COMMAND);

        Map<String, CommandEvents> byCommand = new LinkedHashMap<>();
        List<String> noCommand = new ArrayList<>();
        for (Sticky e : events) {
            List<Sticky> cmds = adj.getOrDefault(e.id, Set.of()).stream().map(byId::get)
                    .filter(x -> x != null && x.type == StickyType.COMMAND).toList();
            boolean byPosition = false;
            if (cmds.isEmpty()) {
                Sticky near = allCommands.stream()
                        .filter(c -> Objects.equals(c.parentFrameId, e.parentFrameId) && e.x - c.x > 0 && e.x - c.x <= PAIR_DX
                                && Math.abs(e.y - c.y) <= PAIR_DY)
                        .min(Comparator.comparingDouble(c -> Math.hypot(e.x - c.x, e.y - c.y))).orElse(null);
                if (near != null) {
                    cmds = List.of(near);
                    byPosition = true;
                }
            }
            if (cmds.isEmpty()) noCommand.add(e.text);
            for (Sticky c : cmds) {
                CommandEvents p = byCommand.computeIfAbsent(c.id, k -> {
                    CommandEvents n = new CommandEvents();
                    n.commandId = k;
                    return n;
                });
                if (!p.eventIds.contains(e.id)) p.eventIds.add(e.id);
                p.byPosition |= byPosition;
            }
        }
        List<Sticky> commands = byCommand.keySet().stream().map(byId::get).toList();

        List<String> warnings = new ArrayList<>();
        if (!noCommand.isEmpty())
            warnings.add(named(noCommand) + "沒有指令觸發：是 Policy 自動觸發（要補紫色 Policy），還是漏了藍色指令？");
        Map<String, String> groupOf = new HashMap<>();
        for (Group other : groups) if (accepted(other) && other != g) other.stickyIds.forEach(id -> groupOf.put(id, other.name));
        for (Sticky c : commands) {
            Set<String> elsewhere = new LinkedHashSet<>();
            for (String id : adj.getOrDefault(c.id, Set.of())) {
                Sticky x = byId.get(id);
                if (x != null && x.type == StickyType.EVENT && !mine.contains(id) && groupOf.containsKey(id)) elsewhere.add(groupOf.get(id));
            }
            if (!elsewhere.isEmpty())
                warnings.add("指令「" + c.text + "」產生的事件也分在「" + String.join("」「", elsewhere) + "」：一個指令通常只由一個 Aggregate 處理，要不要調整分群？");
        }

        Set<String> core = new HashSet<>(mine);
        commands.forEach(c -> core.add(c.id));
        List<Sticky> anchors = new ArrayList<>(events);
        anchors.addAll(commands);
        Map<String, Double> distance = new HashMap<>();
        Map<String, List<String>> linked = new LinkedHashMap<>();
        for (Sticky o : snap.stickies()) {
            if (!CONTEXT_TYPES.contains(o.type)) continue;
            List<String> links = adj.getOrDefault(o.id, Set.of()).stream().filter(core::contains).toList();
            double d = anchors.stream().filter(a -> Objects.equals(a.parentFrameId, o.parentFrameId))
                    .mapToDouble(a -> Math.max(Math.abs(a.x - o.x), Math.abs(a.y - o.y))).min().orElse(Double.MAX_VALUE);
            if (links.isEmpty() && d > NEAR) continue;
            distance.put(o.id, links.isEmpty() ? d : -1);
            linked.put(o.id, new ArrayList<>(links));
        }
        List<Sticky> context = snap.stickies().stream().filter(o -> distance.containsKey(o.id))
                .sorted(Comparator.comparingDouble(o -> distance.get(o.id))).limit(MAX_CONTEXT).toList();
        linked.keySet().retainAll(context.stream().map(o -> o.id).toList());
        return new Wall(events, commands, new ArrayList<>(byCommand.values()), context, linked, warnings);
    }

    /** Fills in what the canvas takes from the board: commands, events, their texts and colors. */
    public static void fromWall(AggregateCanvas c, Group g, Wall w) {
        c.groupId = g.id;
        c.name = g.name;
        c.commands = new ArrayList<>(w.pairs());
        c.eventIds = new ArrayList<>(w.events().stream().map(e -> e.id).toList());
        c.warnings = new ArrayList<>(w.warnings());
        List<Sticky> all = new ArrayList<>(w.events());
        all.addAll(w.commands());
        all.addAll(w.context());
        for (Sticky x : all) {
            c.texts.put(x.id, x.text);
            c.colors.put(x.id, x.color);
        }
    }

    // =====================================================================
    // rules: what people answered
    // =====================================================================

    /** Kept on the canvas: someone said yes, or nobody answered and the board shows it. */
    public static boolean kept(CanvasRule r) {
        return "YES".equals(r.answer) || (r.answer == null && !r.ask);
    }

    /** Still a question: nobody answered and the board does not show it. */
    public static boolean pending(CanvasRule r) {
        return r.answer == null && r.ask;
    }

    /** The checks the canvas authors suggest, phrased as questions; people decide whether to change anything. */
    public static List<String> warnings(AggregateCanvas c) {
        List<String> out = new ArrayList<>(c.warnings);
        long rules = c.rules.stream().filter(AggregateCanvases::kept).count();
        if (c.states.size() > 7)
            out.add("狀態有 " + c.states.size() + " 個，偏多：可能把好幾段流程塞進同一個 Aggregate，要不要拆開？");
        if (c.states.size() <= 2 && rules == 0)
            out.add("狀態只有 " + c.states.size() + " 個、也沒有一定要守的規則：它可能只是在存資料，要不要併進別的 Aggregate？");
        if (rules >= StormLlm.MAX_CANVAS_RULES)
            out.add("一定要守的規則有 " + rules + " 條：這個 Aggregate 偏複雜，寫程式和測試要多花力氣。");
        if (c.policies.size() >= 3 && c.policies.size() > rules)
            out.add("事後補救的規則比一定要守的多：邏輯可能漏到 Aggregate 外面了，要不要把其中幾條改成一定要守？");
        if ("HIGH".equals(c.throughput.levelNow()))
            out.add("流量高：同一個實例常被好幾個人同時改，容易衝突。要不要拆小（例如一人一份）？");
        if ("LARGE".equals(c.size.levelNow()))
            out.add("大小偏大：一個實例累積很多事件，每次處理指令都要讀很多。要不要依期間切開（例如每月一份）？");
        return out;
    }

    // =====================================================================
    // Discord
    // =====================================================================

    static String level(String level) {
        if (level == null) return "";
        return switch (level) {
            case "LOW" -> "低";
            case "HIGH" -> "高";
            case "SMALL" -> "小";
            case "LARGE" -> "大";
            default -> "中";
        };
    }

    public static String text(AggregateCanvas c, int number, int total) {
        StringBuilder sb = new StringBuilder();
        sb.append("**Aggregate 設計畫布 ").append(number).append("/").append(total).append("：「").append(c.name).append("」**（")
                .append(c.eventIds.size()).append(" 張事件、").append(c.commands.size()).append(" 個指令）");
        sb.append("\n**2 描述**：").append(blank(c.description));
        List<String> states = stateLines(c);
        sb.append("\n**3 狀態**：").append(states.isEmpty() ? "（沒有寫出來）" : states.get(0));
        if (states.size() > 1) sb.append("\n　分支：").append(String.join("；", states.subList(1, states.size())));
        sb.append("\n**4 一定要守的規則**");
        if (c.rules.isEmpty()) sb.append("：（白板上看不出來）");
        for (int i = 0; i < c.rules.size(); i++) {
            CanvasRule r = c.rules.get(i);
            sb.append("\n　").append(i + 1).append(". ");
            if (r.ask) sb.append("❓ 待確認：").append(r.text).append(r.answer != null ? "" : "（白板上沒有依據，沒人按就不放）");
            else sb.append(r.text).append(r.basis.isEmpty() ? "" : "\n　　依據：" + r.basis);
            if (r.answer != null) sb.append("（上一版已回答：").append("YES".equals(r.answer) ? "是" : "不是").append("）");
        }
        if (!c.openQuestions.isEmpty()) sb.append("\n　還不知道（建議列為 Hot Spot 問領域專家）：").append(String.join("；", c.openQuestions));
        sb.append("\n**5 事後補救的規則**").append(c.policies.isEmpty() ? "：（白板上看不出來）" : "");
        for (CanvasRule r : c.policies) sb.append("\n　・").append(r.text).append(r.basis.isEmpty() ? "" : "（依據：" + r.basis + "）");
        sb.append("\n**6 處理的指令 → 7 產生的事件**（照白板上的連線）");
        List<String> byPosition = new ArrayList<>();
        for (CommandEvents p : c.commands) {
            String line = textOf(c, p.commandId) + " → " + String.join("、", p.eventIds.stream().map(id -> textOf(c, id)).toList());
            sb.append("\n　").append(line);
            if (p.byPosition) byPosition.add("「" + line + "」");
        }
        if (!byPosition.isEmpty()) sb.append("\n　（").append(String.join("、", byPosition)).append(" 沒有連線，我依位置配對）");
        sb.append("\n**8 流量**：").append(blank(c.throughput.a)).append("｜同時下指令：").append(blank(c.throughput.b))
                .append(" → 衝突機會：").append(level(c.throughput.level)).append("（我的估計，可以改）");
        if (!blank(c.throughput.why).isEmpty()) sb.append("\n　理由：").append(c.throughput.why);
        sb.append("\n**9 大小**：一個實例約 ").append(blank(c.size.a)).append(" 個事件，存在").append(blank(c.size.b))
                .append(" → ").append(level(c.size.level));
        if (!blank(c.size.why).isEmpty()) sb.append("\n　理由：").append(c.size.why);
        List<String> w = warnings(c);
        if (!w.isEmpty()) {
            sb.append("\n**想一想**（要不要改由大家決定）：");
            for (String x : w) sb.append("\n　・").append(x);
        }
        sb.append("\n主持人按［全部照這樣，畫到白板］後，我會在白板上開一個框畫出這張畫布。");
        return sb.toString();
    }

    /** Rules two per row, then throughput, size, and draw / skip / redraft: at most 5 rows. */
    public static List<ActionRow> rows(Session s, AggregateCanvas c) {
        List<ActionRow> rows = new ArrayList<>();
        List<Button> pair = new ArrayList<>();
        List<Integer> open = new ArrayList<>();
        for (int i = 0; i < c.rules.size(); i++) if (c.rules.get(i).answer == null) open.add(i);
        for (int k = 0; k < open.size(); k++) {
            int i = open.get(k);
            pair.add(Button.success(StormIds.button(s, "cv", c.id, "r", String.valueOf(i), "y"), (i + 1) + ". 是"));
            pair.add(Button.danger(StormIds.button(s, "cv", c.id, "r", String.valueOf(i), "n"), (i + 1) + ". 不是"));
            if (pair.size() == 4 || k == open.size() - 1) {
                rows.add(ActionRow.of(pair));
                pair = new ArrayList<>();
            }
        }
        rows.add(ActionRow.of(levels(s, c, "t", "流量", List.of("LOW", "MEDIUM", "HIGH"), c.throughput.levelNow())));
        rows.add(ActionRow.of(levels(s, c, "z", "大小", List.of("SMALL", "MEDIUM", "LARGE"), c.size.levelNow())));
        rows.add(ActionRow.of(Button.success(StormIds.button(s, "cv", c.id, "apply"), "全部照這樣，畫到白板"),
                Button.secondary(StormIds.button(s, "cv", c.id, "skip"), "這個先不畫"),
                Button.secondary(StormIds.button(s, "agg", "canvas", c.groupId), "重新起草這個")));
        return rows;
    }

    private static List<Button> levels(Session s, AggregateCanvas c, String what, String label, List<String> levels, String suggested) {
        List<Button> out = new ArrayList<>();
        for (String l : levels) {
            String id = StormIds.button(s, "cv", c.id, what, l);
            out.add(l.equals(suggested) ? Button.primary(id, label + "：" + level(l) + "（目前）") : Button.secondary(id, label + "：" + level(l)));
        }
        return out;
    }

    /**
     * The main path from the state a new instance starts in, following the first way out of each state, then
     * every other transition as a branch ("A → B（by）"), then states no transition reaches.
     */
    static List<String> stateLines(AggregateCanvas c) {
        List<String> out = new ArrayList<>();
        if (c.transitions.isEmpty()) {
            if (!c.states.isEmpty()) out.add(String.join("、", c.states));
            return out;
        }
        Set<Transition> used = new HashSet<>();
        Transition first = c.transitions.stream().filter(t -> t.from == null || t.from.isEmpty()).findFirst().orElse(null);
        String cur = first != null ? first.to : c.transitions.get(0).from;
        if (first != null) used.add(first);
        List<String> path = new ArrayList<>(List.of(cur));
        while (true) {
            String at = cur;
            Transition next = c.transitions.stream().filter(t -> !used.contains(t) && at.equals(t.from) && !path.contains(t.to)).findFirst().orElse(null);
            if (next == null) break;
            used.add(next);
            path.add(next.to);
            cur = next.to;
        }
        out.add(String.join(" → ", path));
        Set<String> reached = new HashSet<>(path);
        for (Transition t : c.transitions) {
            if (used.contains(t)) continue;
            out.add((t.from == null || t.from.isEmpty() ? "開始" : t.from) + " → " + t.to + (t.by == null || t.by.isEmpty() ? "" : "（" + textOf(c, t.by) + "）"));
            reached.add(t.to);
        }
        List<String> rest = c.states.stream().filter(x -> !reached.contains(x)).toList();
        if (!rest.isEmpty()) out.add("其他狀態：" + String.join("、", rest));
        return out;
    }

    static List<String> transitions(AggregateCanvas c) {
        List<String> out = new ArrayList<>();
        for (Transition t : c.transitions) {
            String by = t.by == null || t.by.isEmpty() ? "" : "（" + textOf(c, t.by) + "）";
            out.add((t.from == null || t.from.isEmpty() ? "開始" : t.from) + " → " + t.to + by);
        }
        return out;
    }

    static String textOf(AggregateCanvas c, String id) {
        return c.texts.getOrDefault(id, id);
    }

    private static String named(List<String> texts) {
        List<String> shown = texts.subList(0, Math.min(MAX_NAMED, texts.size()));
        return "「" + String.join("」「", shown) + "」" + (texts.size() > MAX_NAMED ? "等 " + texts.size() + " 張" : "");
    }

    private static String blank(String text) {
        return text == null ? "" : text;
    }

    // =====================================================================
    // Markdown
    // =====================================================================

    public static String markdown(String focus, List<AggregateCanvas> canvases) {
        StringBuilder sb = new StringBuilder("# Aggregate 設計畫布（全部待人工審核）\n\n");
        sb.append(CREDIT).append("。bot 起草，規則由參加的人確認。\n\n主軸：").append(focus == null ? "" : focus).append("\n");
        for (AggregateCanvas c : canvases) {
            sb.append("\n## ").append(c.name).append("\n\n");
            sb.append("1. 名稱：").append(c.name).append("\n");
            sb.append("2. 描述：").append(blank(c.description)).append("\n");
            List<String> lines = stateLines(c);
            sb.append("3. 狀態：").append(lines.isEmpty() ? "" : lines.get(0)).append("\n");
            for (String t : transitions(c)) sb.append("   - ").append(t).append("\n");
            sb.append("4. 一定要守的規則：\n");
            for (CanvasRule r : c.rules) {
                if ("NO".equals(r.answer)) continue;
                sb.append("   - ").append(pending(r) ? "待確認：" : "").append(r.text)
                        .append(blank(r.basis).isEmpty() ? "" : "（依據：" + r.basis + "）")
                        .append("YES".equals(r.answer) ? "（已確認）" : pending(r) ? "" : "（沒人回答，照 bot 的判斷）").append("\n");
            }
            for (String q : c.openQuestions) sb.append("   - 還不知道：").append(q).append("\n");
            sb.append("5. 事後補救的規則：\n");
            for (CanvasRule r : c.policies) sb.append("   - ").append(r.text).append(blank(r.basis).isEmpty() ? "" : "（依據：" + r.basis + "）").append("\n");
            sb.append("6. 處理的指令 → 7. 產生的事件：\n");
            for (CommandEvents p : c.commands)
                sb.append("   - ").append(textOf(c, p.commandId)).append(" → ")
                        .append(String.join("、", p.eventIds.stream().map(id -> textOf(c, id)).toList())).append("\n");
            sb.append("8. 流量：").append(blank(c.throughput.a)).append("；同時下指令：").append(blank(c.throughput.b))
                    .append("；衝突機會：").append(level(c.throughput.levelNow())).append("\n");
            sb.append("9. 大小：約 ").append(blank(c.size.a)).append(" 個事件，存在").append(blank(c.size.b))
                    .append("；").append(level(c.size.levelNow())).append("\n");
            List<String> w = warnings(c);
            if (!w.isEmpty()) {
                sb.append("\n想一想：\n");
                for (String x : w) sb.append("- ").append(x).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * Per command id, the kept rules checked when it is handled (for the backlog): the commands a rule cites,
     * and the command creating the latest event it cites ("no Y before X" is checked at Y). A rule citing
     * neither (a confirmed candidate) goes to the commands sharing the most words with it, or else to all.
     */
    public static Map<String, List<String>> rulesByCommand(List<AggregateCanvas> canvases) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (AggregateCanvas c : latest(canvases)) {
            Map<String, String> creator = new HashMap<>();
            Set<String> commands = new HashSet<>();
            for (CommandEvents p : c.commands) {
                commands.add(p.commandId);
                for (String e : p.eventIds) creator.putIfAbsent(e, p.commandId);
            }
            for (CanvasRule r : c.rules) {
                if (!kept(r)) continue;
                Set<String> at = new LinkedHashSet<>();
                r.evidenceIds.stream().filter(commands::contains).forEach(at::add);
                String last = null;
                for (String e : c.eventIds) if (r.evidenceIds.contains(e) && creator.containsKey(e)) last = creator.get(e);
                if (last != null) at.add(last);
                if (at.isEmpty()) at.addAll(closest(r.text, c));
                for (String cmd : at) out.computeIfAbsent(cmd, k -> new ArrayList<>()).add(r.text);
            }
        }
        return out;
    }

    /** The commands of the canvas whose text shares the most two-character pieces with the text (all on a tie at 0). */
    static List<String> closest(String text, AggregateCanvas c) {
        Set<String> mine = bigrams(text);
        int best = 0;
        List<String> out = new ArrayList<>();
        for (CommandEvents p : c.commands) {
            Set<String> b = bigrams(textOf(c, p.commandId));
            b.retainAll(mine);
            if (b.size() > best) {
                best = b.size();
                out.clear();
            }
            if (b.size() == best) out.add(p.commandId);
        }
        return out;
    }

    private static Set<String> bigrams(String text) {
        String t = norm(text);
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 1 < t.length(); i++) out.add(t.substring(i, i + 2));
        return out;
    }

    /** Per Aggregate, the newest canvas drawn on the board, or else the newest proposal (skipped and replaced ones never). */
    public static List<AggregateCanvas> latest(List<AggregateCanvas> canvases) {
        Map<String, AggregateCanvas> byGroup = new LinkedHashMap<>();
        for (AggregateCanvas c : canvases) {
            if ("SKIPPED".equals(c.status) || "REPLACED".equals(c.status)) continue;
            AggregateCanvas had = byGroup.get(c.groupId);
            if (had == null || !"DRAWN".equals(had.status) || "DRAWN".equals(c.status)) byGroup.put(c.groupId, c);
        }
        return new ArrayList<>(byGroup.values());
    }

    /**
     * What people already decided on an earlier canvas of the same Aggregate carries over to a new draft:
     * answers to a rule with the same text, and the levels they picked. Returns how many answers carried over.
     */
    public static int carryOver(AggregateCanvas from, AggregateCanvas to) {
        if (from == null) return 0;
        int n = 0;
        for (CanvasRule r : to.rules)
            for (CanvasRule old : from.rules)
                if (old.answer != null && norm(old.text).equals(norm(r.text))) {
                    r.answer = old.answer;
                    r.answeredBy = old.answeredBy;
                    n++;
                    break;
                }
        if (from.throughput.chosen != null) {
            to.throughput.chosen = from.throughput.chosen;
            to.throughput.chosenBy = from.throughput.chosenBy;
            n++;
        }
        if (from.size.chosen != null) {
            to.size.chosen = from.size.chosen;
            to.size.chosenBy = from.size.chosenBy;
            n++;
        }
        return n;
    }

    private static String norm(String text) {
        return text == null ? "" : text.replaceAll("[\\s，。、？?！!]", "");
    }

    // =====================================================================
    // the frame on the board
    // =====================================================================

    /**
     * One thing to put in the frame, center x and y relative to the frame's top-left corner. kind: box (a cell),
     * text (first line bold), note (a copy of a sticky; text and color), credit (small text).
     */
    public record Item(String kind, String text, String color, double x, double y, double width, double height, int fontSize) {
    }

    public record Layout(double width, double height, List<Item> items) {
    }

    static final double WIDTH = 3000, MARGIN = 80, GAP = 40, PAD = 36, NOTE_W = 200, NOTE_H = 228, NOTE_GAP = 24;
    static final int TITLE_FONT = 56, BODY_FONT = 32, CREDIT_FONT = 22;

    /** The demo canvas's layout: name | description; states; rules | policies | commands; events | throughput | size. */
    public static Layout layout(AggregateCanvas c) {
        List<Item> items = new ArrayList<>();
        double inner = WIDTH - 2 * MARGIN;
        double y = MARGIN;
        double titleH = textHeight("Aggregate：" + c.name, inner, TITLE_FONT);
        items.add(new Item("text", "Aggregate：" + c.name, null, MARGIN + inner / 2, y + titleH / 2, inner, titleH, TITLE_FONT));
        y += titleH + GAP;

        double third = (inner - 2 * GAP) / 3;
        y = row(items, y, List.of(new Cell("1 名稱", c.name, null, third), new Cell("2 描述", blank(c.description), null, inner - third - GAP)));
        List<String> states = new ArrayList<>();
        List<String> lines = stateLines(c);
        if (!lines.isEmpty()) states.add(lines.get(0));
        for (String b : lines.subList(Math.min(1, lines.size()), lines.size())) states.add("分支：" + b);
        y = row(items, y, List.of(new Cell("3 狀態怎麼變", String.join("\n", states), null, inner)));

        List<String> rules = new ArrayList<>();
        int n = 1;
        for (CanvasRule r : c.rules) {
            if (kept(r)) rules.add((n++) + ". " + r.text);
            else if (pending(r)) rules.add("？ " + r.text + "（待確認）");
        }
        for (String q : c.openQuestions) rules.add("？ " + q);
        List<String> policies = c.policies.stream().map(r -> "・" + r.text).toList();
        List<String> commandIds = c.commands.stream().map(p -> p.commandId).toList();
        y = row(items, y, List.of(new Cell("4 一定要守的規則", String.join("\n", rules), null, third),
                new Cell("5 事後補救的規則", String.join("\n", policies), null, third),
                new Cell("6 處理的指令", "", notes(c, commandIds), third)));
        String throughput = "平常／尖峰：" + blank(c.throughput.a) + "\n同時下指令：" + blank(c.throughput.b)
                + "\n衝突機會：" + level(c.throughput.levelNow());
        String size = "每個實例約 " + blank(c.size.a) + " 個事件\n存在" + blank(c.size.b) + "\n大小：" + level(c.size.levelNow());
        y = row(items, y, List.of(new Cell("7 產生的事件", "", notes(c, c.eventIds), third),
                new Cell("8 流量", throughput, null, third), new Cell("9 大小", size, null, third)));

        double creditH = textHeight(CREDIT, inner, CREDIT_FONT);
        items.add(new Item("credit", CREDIT + "；bot 起草、大家確認", null, MARGIN + inner / 2, y + creditH / 2, inner, creditH, CREDIT_FONT));
        y += creditH + MARGIN;
        return new Layout(WIDTH, y, items);
    }

    private record Cell(String title, String body, List<String[]> notes, double width) {
    }

    private static List<String[]> notes(AggregateCanvas c, List<String> ids) {
        List<String[]> out = new ArrayList<>();
        for (String id : ids) out.add(new String[]{textOf(c, id), c.colors.getOrDefault(id, "orange")});
        return out;
    }

    /** Lays out one row of cells starting at top; returns the top of the next row. */
    private static double row(List<Item> items, double top, List<Cell> cells) {
        double height = 0;
        List<Double> heights = new ArrayList<>();
        for (Cell cell : cells) {
            double innerW = cell.width - 2 * PAD;
            double h = textHeight(cell.title + (cell.body.isEmpty() ? "" : "\n" + cell.body), innerW, BODY_FONT);
            if (cell.notes != null && !cell.notes.isEmpty()) {
                int perRow = Math.max(1, (int) ((innerW + NOTE_GAP) / (NOTE_W + NOTE_GAP)));
                int rows = (cell.notes.size() + perRow - 1) / perRow;
                h += NOTE_GAP + rows * (NOTE_H + NOTE_GAP);
            }
            heights.add(h);
            height = Math.max(height, h + 2 * PAD);
        }
        double left = MARGIN;
        for (int i = 0; i < cells.size(); i++) {
            Cell cell = cells.get(i);
            double innerW = cell.width - 2 * PAD;
            items.add(new Item("box", "", null, left + cell.width / 2, top + height / 2, cell.width, height, 0));
            String text = cell.title + (cell.body.isEmpty() ? "" : "\n" + cell.body);
            double textH = textHeight(text, innerW, BODY_FONT);
            items.add(new Item("text", text, null, left + PAD + innerW / 2, top + PAD + textH / 2, innerW, textH, BODY_FONT));
            if (cell.notes != null) {
                int perRow = Math.max(1, (int) ((innerW + NOTE_GAP) / (NOTE_W + NOTE_GAP)));
                double noteTop = top + PAD + textH + NOTE_GAP;
                for (int k = 0; k < cell.notes.size(); k++) {
                    int r = k / perRow, col = k % perRow;
                    double x = left + PAD + col * (NOTE_W + NOTE_GAP) + NOTE_W / 2;
                    double yy = noteTop + r * (NOTE_H + NOTE_GAP) + NOTE_H / 2;
                    items.add(new Item("note", cell.notes.get(k)[0], cell.notes.get(k)[1], x, yy, NOTE_W, NOTE_H, 0));
                }
            }
            left += cell.width + GAP;
        }
        return top + height + GAP;
    }

    /** Estimated height of a text item: full-width characters are about one font size wide, others about half. */
    static double textHeight(String text, double width, int font) {
        int lines = 0;
        for (String para : text.split("\n", -1)) {
            double w = 0;
            for (int i = 0; i < para.length(); i++) w += para.charAt(i) < 0x2E80 ? font * 0.6 : font;
            lines += Math.max(1, (int) Math.ceil(w / width));
        }
        return lines * font * 1.5 + font * 0.5;
    }

    /** Where a new canvas frame goes: right of the last canvas frame, or below everything on the board. */
    public static double[] placement(BoardSnapshot snap, List<AggregateCanvas> canvases, Layout layout) {
        double right = Double.NEGATIVE_INFINITY, top = 0;
        for (AggregateCanvas c : canvases) {
            if (c.frameId == null || !snap.frames().containsKey(c.frameId)) continue;
            var f = snap.frames().get(c.frameId);
            if (f.x() + f.width() / 2 > right) {
                right = f.x() + f.width() / 2;
                top = f.y() - f.height() / 2;
            }
        }
        if (right != Double.NEGATIVE_INFINITY) return new double[]{right + 400 + layout.width() / 2, top + layout.height() / 2};
        double minX = Double.MAX_VALUE, maxY = Double.NEGATIVE_INFINITY;
        for (var f : snap.frames().values()) {
            minX = Math.min(minX, f.x() - f.width() / 2);
            maxY = Math.max(maxY, f.y() + f.height() / 2);
        }
        for (Sticky s : snap.stickies()) {
            if (s.parentFrameId != null) continue;
            minX = Math.min(minX, s.x - s.width / 2);
            maxY = Math.max(maxY, s.y + s.height / 2);
        }
        if (minX == Double.MAX_VALUE) {
            minX = 0;
            maxY = 0;
        }
        return new double[]{minX + layout.width() / 2, maxY + 800 + layout.height() / 2};
    }
}
