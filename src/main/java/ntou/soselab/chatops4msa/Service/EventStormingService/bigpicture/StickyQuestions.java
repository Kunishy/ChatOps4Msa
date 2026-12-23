package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;

import java.util.*;

/**
 * The bot's questions about single stickies, and their answers. 整理 (in 整理並排時間軸) finds duplicates (code) and noise
 * (LLM labels); the other steps add gap, order, question and external-system questions.
 *
 * <p>When a question is shown depends on Proposal.batch: a batch number above 0 is posted in the thread, at most
 * {@link SpeechGate#BATCH_SIZE} per message, the next batch once one is answered; 0 is only counted in a one-line
 * reminder until someone presses [展開]; -1 waits for a later step; {@link #PRIVATE_BATCH} goes to the sticky's
 * author in a private message.
 */
public class StickyQuestions {

    /** Priority when one sticky has several labels; only the first is asked. */
    private static final List<String> LABEL_PRIORITY = List.of(
            "out_of_scope", "unsure_scope", "unclear", "not_event", "too_coarse", "too_technical", "color_mismatch");
    /** In familiar mode only these are asked one by one; the rest are counted in the reminder. */
    private static final Set<String> FAMILIAR_ITEMIZED = Set.of("out_of_scope", "unsure_scope", "unclear");
    /**
     * Questions about how one person wrote their own sticky go to that person in a private message, so nobody
     * is called out in front of the group. Scope and duplicates stay in the thread: those are the group's call.
     */
    private static final Set<String> PRIVATE_LABELS = Set.of("unclear", "not_event", "too_technical", "too_coarse", "color_mismatch");
    private static final int REMINDER_ONLY = 0;
    private static final int LATER_STEP = -1;
    static final int PRIVATE_BATCH = -2;
    /** Questions per private message: one row of buttons each, and a message holds 5 rows. */
    private static final int DM_MAX = 5;

    private final StormKit kit;
    private final SimilarityService similarity;
    private final StormLlm llm;
    private final MiroEditor editor;

    public StickyQuestions(StormKit kit, SimilarityService similarity, StormLlm llm, MiroEditor editor) {
        this.kit = kit;
        this.similarity = similarity;
        this.llm = llm;
        this.editor = editor;
    }

    // ---------------- 整理 (the first half of 整理並排時間軸) ----------------

    public void cleanup(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.NOISE_QUESTION)) return;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        Batcher batches = new Batcher(1);
        Set<String> inMerge = new HashSet<>();
        for (List<Sticky> group : similarity.duplicateGroups(snap.ofType(StickyType.EVENT), keptApartPairs(s))) {
            List<String> ids = group.stream().map(x -> x.id).toList();
            inMerge.addAll(ids);
            String texts = String.join("／", group.stream().map(x -> "「" + x.text + "」").toList());
            kit.proposal(s, Proposals.MERGE, null, ids, texts + " 是同一件事嗎？", batches.next());
        }

        List<Sticky> toClassify = snap.stickies().stream().filter(x -> x.type != StickyType.HOTSPOT).toList();
        Map<String, Sticky> byId = StormKit.byId(snap);
        for (StormLlm.Label l : llm.classifyStickies(s, toClassify)) {
            Sticky st = byId.get(l.stickyId());
            if (st == null) continue;
            // questions and external systems wait for their own steps (Hot Spot and 人員與外部系統)
            if (l.labels().contains("question")) kit.proposal(s, Proposals.LABEL_LATER, "question", List.of(st.id), l.evidence(), LATER_STEP);
            if (l.labels().contains("external_system")) kit.proposal(s, Proposals.LABEL_LATER, "external_system", List.of(st.id), l.evidence(), LATER_STEP);
            if (inMerge.contains(st.id)) continue;
            String label = LABEL_PRIORITY.stream().filter(l.labels()::contains).findFirst().orElse(null);
            if (label == null) continue;
            boolean itemized = s.mode == Mode.NOVICE || FAMILIAR_ITEMIZED.contains(label);
            String author = itemized ? privateAuthor(s, st, label) : null;
            if (author != null) kit.proposal(s, Proposals.LABEL, label, List.of(st.id), l.evidence(), PRIVATE_BATCH).privateTo = author;
            else kit.proposal(s, Proposals.LABEL, label, List.of(st.id), l.evidence(), itemized ? batches.next() : REMINDER_ONLY);
        }
        kit.store.save(s);
        if (s.proposals.stream().noneMatch(p -> !p.resolved && isCleanup(p))) {
            kit.msg.post(s, "沒有發現需要整理的便利貼。");
            return;
        }
        askAll(s, snap);
    }

    /**
     * True while a cleanup question that was asked (in the thread or privately) has no answer; the ones only
     * counted in the [展開] reminder do not hold anything up.
     */
    public static boolean cleanupOpen(Session s) {
        return s.proposals.stream().anyMatch(p -> !p.resolved && isCleanup(p) && (p.batch > 0 || p.batch == PRIVATE_BATCH));
    }

    /** Answers to the questions (p) are listed by StepRunner: the last one starts the timeline. */
    public void buttons(ButtonTable t) {
        t.on("expand", (s, actor, name, b) -> expand(s), "展開提醒");
    }

    /** What /storming history calls an answer. */
    public static String answerLabel(Session s, Press b) {
        Proposal p = s.proposals.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null);
        if (p != null && p.privateTo != null) return "回覆私下的便利貼問題"; // undo is announced: keep it neutral
        return StormKit.choiceLabel(b.arg(1)) + (p == null || p.text == null ? "" : "「" + StormKit.truncate(p.text, 24) + "」");
    }

    /** [展開]: the questions only counted in the reminder are asked one by one (privately when they can be). */
    private ButtonResult expand(Session s) {
        BoardSnapshot snap = kit.readQuiet(s);
        Map<String, Sticky> stickies = StormKit.byId(snap);
        Batcher batches = new Batcher(maxBatch(s) + 1);
        for (Proposal p : s.proposals) {
            if (p.resolved || !Proposals.LABEL.equals(p.kind) || p.batch != REMINDER_ONLY) continue;
            p.messageId = null;
            String author = p.stickyIds.isEmpty() ? null : privateAuthor(s, stickies.get(p.stickyIds.get(0)), p.label);
            if (author != null) {
                p.privateTo = author;
                p.batch = PRIVATE_BATCH;
            } else p.batch = batches.next();
        }
        askAll(s, snap);
        return ButtonResult.done("已展開");
    }

    /** The questions put aside for a later step (question, external_system) are asked now, in batches. */
    public void releaseLater(Session s, String label, BoardSnapshot snap) {
        Batcher batches = new Batcher(maxBatch(s) + 1);
        for (Proposal p : s.proposals) {
            if (!Proposals.LABEL_LATER.equals(p.kind) || !label.equals(p.label) || p.resolved) continue;
            p.kind = Proposals.LABEL;
            p.batch = batches.next();
        }
        postNextBatch(s, snap);
    }

    /** Private questions first (those that fail come back as a batch), then the thread's next batch. */
    private void askAll(Session s, BoardSnapshot snap) {
        int[] sent = sendPrivate(s, snap);
        postNextBatch(s, snap);
        if (sent[0] > 0) kit.msg.post(s, privateNotice(s, sent));
    }

    private static boolean isCleanup(Proposal p) {
        return Proposals.MERGE.equals(p.kind) || Proposals.LABEL.equals(p.kind);
    }

    private static int maxBatch(Session s) {
        return s.proposals.stream().mapToInt(p -> p.batch).max().orElse(0);
    }

    /** Hands out batch numbers, SpeechGate.BATCH_SIZE questions to a batch. */
    private static final class Batcher {
        private int batch, inBatch;

        Batcher(int first) {
            batch = first;
        }

        int next() {
            if (inBatch == SpeechGate.BATCH_SIZE) {
                batch++;
                inBatch = 0;
            }
            inBatch++;
            return batch;
        }
    }

    private Set<String> keptApartPairs(Session s) {
        Set<String> pairs = new HashSet<>();
        for (Decision d : s.decisions) {
            if (!"KEEP".equals(d.type)) continue;
            for (int i = 0; i < d.subjects.size(); i++)
                for (int j = i + 1; j < d.subjects.size(); j++) pairs.add(StormRules.pairKey(d.subjects.get(i), d.subjects.get(j)));
        }
        return pairs;
    }

    // ---------------- private questions ----------------

    /** The Discord id to ask privately about this sticky, or null when the question belongs in the thread. */
    private String privateAuthor(Session s, Sticky st, String label) {
        if (label == null || !PRIVATE_LABELS.contains(label)) return null;
        String author = StormKit.authorDiscordId(s, st);
        return author != null && StormKit.takesPart(s, author) ? author : null;
    }

    /**
     * Sends every unsent private question to its author, at most DM_MAX in one message. A question whose
     * message cannot be delivered (DMs closed, Discord down) goes back to the thread as a new batch.
     * Returns {questions sent, people asked}.
     */
    private int[] sendPrivate(Session s, BoardSnapshot snap) {
        Map<String, Sticky> byId = StormKit.byId(snap);
        Map<String, List<Proposal>> byAuthor = new LinkedHashMap<>();
        for (Proposal p : s.proposals)
            if (!p.resolved && p.privateTo != null && p.messageId == null)
                byAuthor.computeIfAbsent(p.privateTo, k -> new ArrayList<>()).add(p);
        int questions = 0, people = 0;
        List<Proposal> failed = new ArrayList<>();
        for (Map.Entry<String, List<Proposal>> e : byAuthor.entrySet()) {
            List<Proposal> mine = e.getValue();
            boolean reached = false;
            for (int i = 0; i < mine.size(); i += DM_MAX) {
                List<Proposal> part = mine.subList(i, Math.min(mine.size(), i + DM_MAX));
                StringBuilder sb = new StringBuilder("（" + s.name + "）整理便利貼：下面是你寫的便利貼。這則訊息只有你看得到，怎麼處理由你決定。");
                List<ActionRow> rows = new ArrayList<>();
                int n = 0;
                for (Proposal p : part) {
                    String mark = mark(n++);
                    sb.append("\n").append(mark).append(" ").append(privateQuestionText(s, p, byId));
                    rows.add(ActionRow.of(privateButtons(s, p, mark)));
                }
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("to", e.getKey());
                detail.put("proposals", part.stream().map(p -> p.id).toList());
                detail.put("labels", part.stream().map(p -> p.label).toList());
                if (kit.msg.dmNow(e.getKey(), sb.toString(), rows)) {
                    part.forEach(p -> p.messageId = "dm");
                    questions += part.size();
                    reached = true;
                    kit.store.log(s.id, "bot", "private_question", detail);
                } else {
                    failed.addAll(part);
                    kit.store.log(s.id, "bot", "private_question_failed", detail);
                }
            }
            if (reached) people++;
        }
        Batcher batches = new Batcher(maxBatch(s) + 1);
        for (Proposal p : failed) {
            p.privateTo = null;
            p.batch = batches.next();
            p.messageId = null;
        }
        kit.store.save(s);
        return new int[]{questions, people};
    }

    private static String privateNotice(Session s, int[] sent) {
        return "另外 " + sent[0] + " 張跟寫法有關的，我私訊問了作者（" + sent[1] + " 位），由他們自己決定。";
    }

    /** The question as said to the sticky's author. */
    private static String privateQuestionText(Session s, Proposal p, Map<String, Sticky> byId) {
        String t = stickyText(p, byId);
        String evidence = p.text == null || p.text.isBlank() ? "" : (s.mode == Mode.NOVICE ? "\n　為什麼：" : "\n　依據：") + p.text;
        return switch (p.label) {
            case "unclear" -> t + " 我看不太懂，可以在白板上改寫得更清楚嗎？" + evidence;
            case "not_event" -> t + " 看起來是意見或需求，不是已經發生的事。要移到停車場嗎？" + evidence;
            case "too_technical" -> t + " 比較像系統的做法。可以改寫成業務上發生的事嗎？" + evidence;
            case "too_coarse" -> t + " 涵蓋的範圍有點大。可以改寫成某一個時間點發生的事嗎？" + evidence;
            case "color_mismatch" -> t + " 看起來是事件，要改成橙色嗎？" + evidence;
            default -> t + evidence;
        };
    }

    private static List<Button> privateButtons(Session s, Proposal p, String mark) {
        return switch (p.label) {
            case "unclear", "too_technical", "too_coarse" -> List.of(
                    answerButton(Button::primary, s, p, "fixed", mark + "我改好了"),
                    answerButton(Button::danger, s, p, "delete", mark + "刪掉這張"),
                    answerButton(Button::secondary, s, p, "keep", mark + "保留原樣"));
            case "not_event" -> List.of(
                    answerButton(Button::primary, s, p, "park", mark + "移到停車場"), answerButton(Button::secondary, s, p, "keep", mark + "保留原樣"));
            case "color_mismatch" -> List.of(
                    answerButton(Button::primary, s, p, "recolor", mark + "改成橙色"), answerButton(Button::secondary, s, p, "keep", mark + "保留原樣"));
            default -> threadButtons(s, p, mark);
        };
    }

    // ---------------- questions in the thread ----------------

    /** Posts the next unposted batch (at most 3 questions in one message), plus the one-line reminder once. */
    private void postNextBatch(Session s, BoardSnapshot snap) {
        OptionalInt nextBatch = s.proposals.stream()
                .filter(p -> !p.resolved && p.messageId == null && p.batch > 0 && isCleanup(p))
                .mapToInt(p -> p.batch).min();
        List<Proposal> reminders = s.proposals.stream()
                .filter(p -> !p.resolved && Proposals.LABEL.equals(p.kind) && p.batch == REMINDER_ONLY && p.messageId == null).toList();
        if (nextBatch.isPresent()) {
            Map<String, Sticky> byId = StormKit.byId(snap);
            List<Proposal> items = s.proposals.stream()
                    .filter(p -> p.batch == nextBatch.getAsInt() && !p.resolved && p.messageId == null).toList();
            StringBuilder sb = new StringBuilder("整理便利貼（第 " + nextBatch.getAsInt() + " 批）：");
            List<Button> buttons = new ArrayList<>();
            int n = 0;
            for (Proposal p : items) {
                String mark = mark(n++);
                sb.append("\n").append(mark).append(" ").append(questionText(s, p, byId));
                buttons.addAll(threadButtons(s, p, mark));
                p.messageId = "posted";
            }
            // the reason for asking about duplicates is the same each time: said once per message
            if (s.mode == Mode.NOVICE && items.stream().anyMatch(p -> Proposals.MERGE.equals(p.kind)))
                sb.append("\n（同一件事寫成多張，時間軸會重複、投票會分散。）");
            kit.store.save(s);
            kit.msg.post(s, sb.toString(), buttons);
        }
        if (!reminders.isEmpty()) postReminder(s, reminders);
    }

    private void postReminder(Session s, List<Proposal> reminders) {
        Map<String, Long> counts = new TreeMap<>();
        for (Proposal p : reminders) counts.merge(labelName(p.label), 1L, Long::sum);
        List<String> parts = new ArrayList<>();
        counts.forEach((k, v) -> parts.add(v + " 張" + k));
        reminders.forEach(p -> p.messageId = "reminded");
        kit.store.save(s);
        kit.msg.post(s, "另有 " + String.join("、", parts) + "，要看按［展開］。",
                List.of(Button.secondary(StormIds.button(s, "expand"), "展開")));
    }

    private static String questionText(Session s, Proposal p, Map<String, Sticky> byId) {
        if (Proposals.MERGE.equals(p.kind))
            return p.text;
        String t = stickyText(p, byId);
        String evidence = p.text == null || p.text.isBlank() ? "" : (s.mode == Mode.NOVICE ? "\n　為什麼：" : "\n　依據：") + p.text;
        return switch (p.label) {
            case "out_of_scope", "unsure_scope" -> t + " 和這場的主軸有關嗎？" + evidence;
            case "unclear" -> {
                String author = StormKit.authorDiscordId(s, p.stickyIds.isEmpty() ? null : byId.get(p.stickyIds.get(0)));
                yield author != null ? "<@" + author + "> " + t + " 指的是什麼？" : t + " 的作者不在場。我看不懂是因為：" + p.text;
            }
            case "not_event" -> t + " 看起來是意見或需求，不是事件。要移到停車場嗎？" + evidence;
            case "too_technical" -> t + " 是業務上發生的事，還是系統的做法？" + evidence;
            case "too_coarse" -> t + " 指的是哪一個時間點？" + evidence;
            case "color_mismatch" -> t + " 看起來是事件，要改成橙色嗎？" + evidence;
            case "question" -> t + " 是一個問題，要改成 Hot Spot 嗎？";
            case "external_system" -> t + " 是外部系統嗎？要改成淺黃色嗎？";
            default -> t;
        };
    }

    private static List<Button> threadButtons(Session s, Proposal p, String mark) {
        if (Proposals.MERGE.equals(p.kind))
            return List.of(answerButton(Button::primary, s, p, "merge", mark + "合併"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
        return switch (p.label) {
            case "out_of_scope", "unsure_scope", "not_event" -> List.of(
                    answerButton(Button::primary, s, p, "park", mark + "移到停車場"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
            case "unclear" -> List.of(
                    answerButton(Button::danger, s, p, "delete", mark + "刪除"), answerButton(Button::secondary, s, p, "skip", mark + "跳過"));
            case "too_technical", "too_coarse" -> List.of(
                    answerButton(Button::danger, s, p, "delete", mark + "刪除"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
            case "color_mismatch" -> List.of(
                    answerButton(Button::primary, s, p, "recolor", mark + "改成橙色"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
            case "question" -> List.of(
                    answerButton(Button::primary, s, p, "hotspot", mark + "改成 Hot Spot"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
            case "external_system" -> List.of(
                    answerButton(Button::primary, s, p, "external", mark + "改成外部系統"), answerButton(Button::secondary, s, p, "keep", mark + "保留"));
            default -> List.of(answerButton(Button::secondary, s, p, "skip", mark + "跳過"));
        };
    }

    /** A button that answers proposal p: st:{session}:p:{proposal}:{choice}. */
    public static Button answerButton(java.util.function.BiFunction<String, String, Button> style, Session s, Proposal p, String choice, String label) {
        return style.apply(StormIds.button(s, "p", p.id, choice), label);
    }

    private static String mark(int i) {
        return StormKit.MARKS.substring(i, i + 1);
    }

    private static String stickyText(Proposal p, Map<String, Sticky> byId) {
        Sticky st = p.stickyIds.isEmpty() ? null : byId.get(p.stickyIds.get(0));
        return st == null ? "這張便利貼" : "「" + st.text + "」";
    }

    private static String labelName(String label) {
        return switch (label) {
            case "not_event" -> "可能不是事件";
            case "too_technical" -> "可能太技術";
            case "too_coarse" -> "可能太籠統";
            case "color_mismatch" -> "顏色可能貼錯";
            default -> label;
        };
    }

    // ---------------- answers ----------------

    /** Someone pressed an answer to a sticky question (st:{session}:p:{proposal}:{choice}). */
    public ButtonResult answer(Session s, String actor, String actorName, String proposalId, String choice) {
        Proposal p = s.proposals.stream().filter(x -> x.id.equals(proposalId)).findFirst().orElse(null);
        if (p == null || p.resolved) return ButtonResult.reply("這一題已經處理過了。");
        if (p.privateTo != null && !p.privateTo.equals(actor)) return ButtonResult.reply("這一題是私下問作者的，由作者決定。");
        String token = kit.token(s);
        String miroNote = "";
        int decisionsBefore = s.decisions.size();
        try {
            switch (choice) {
                case "merge" -> {
                    for (String id : p.stickyIds.subList(1, p.stickyIds.size())) if (token != null) editor.delete(token, s.boardId, id);
                    kit.decide(s, "MERGE", p.stickyIds, "保留第一張", null, actor);
                }
                case "keep" -> kit.decide(s, "KEEP", p.stickyIds, "保留", null, actor);
                case "skip" -> kit.decide(s, "SKIP", p.stickyIds, "跳過", null, actor);
                case "delete" -> {
                    if (token != null) editor.delete(token, s.boardId, p.stickyIds.get(0));
                    kit.decide(s, "DELETE", p.stickyIds, "刪除", p.text, actor);
                }
                case "park" -> {
                    BoardSnapshot snap = kit.readQuiet(s);
                    String frame = snap == null ? null : snap.parkingFrameId();
                    if (frame != null && token != null) editor.moveToFrame(token, s.boardId, p.stickyIds.get(0), frame);
                    else miroNote = "（白板上沒有標題含「停車場」的 frame，請手動移過去）";
                    kit.decide(s, "PARK", p.stickyIds, "移到停車場", null, actor);
                }
                case "recolor" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "orange");
                    kit.decide(s, "RECOLOR", p.stickyIds, "orange", null, actor);
                }
                case "hotspot" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "pink");
                    kit.decide(s, "TO_HOTSPOT", p.stickyIds, "pink", null, actor);
                }
                case "external" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "light_yellow");
                    kit.decide(s, "RECOLOR", p.stickyIds, "light_yellow", null, actor);
                }
                case "fixed" -> kit.decide(s, "REWORDED", p.stickyIds, "作者改寫", null, actor);
                case "filled" -> kit.decide(s, "GAP_FILLED", p.stickyIds, p.text, null, actor);
                case "unknown" -> {
                    OpenItem o = new OpenItem();
                    o.id = StormKit.shortId(6);
                    o.kind = "QUESTION";
                    o.text = p.text;
                    s.openItems.add(o);
                    kit.decide(s, "GAP_UNKNOWN", p.stickyIds, "列為待查 #" + o.id, null, actor);
                }
                default -> {
                    return ButtonResult.reply("不認得的選項。");
                }
            }
        } catch (MiroClient.MiroApiException e) {
            miroNote = "（Miro 沒有改成功：" + e.toUserMessage() + "，請手動處理）";
            kit.decide(s, "MIRO_FAILED", p.stickyIds, choice, null, actor);
        }
        p.resolved = true;
        if (p.privateTo != null) {
            // kept in the log for the study, but the export does not say who or why
            for (Decision d : s.decisions.subList(decisionsBefore, s.decisions.size())) {
                d.privately = true;
                d.reason = null;
            }
            kit.store.log(s.id, actor, "private_answer", Map.of("proposal", p.id, "label", p.label, "choice", choice));
        }
        kit.store.save(s);
        boolean batchDone = s.proposals.stream().noneMatch(x -> x.batch == p.batch && !x.resolved && "posted".equals(x.messageId));
        if (p.batch > 0 && batchDone && isCleanup(p)) postNextBatch(s, kit.readQuiet(s));
        String line = actorName + "：" + StormKit.choiceLabel(choice) + miroNote;
        return miroNote.isEmpty() ? ButtonResult.answered(line) : ButtonResult.answeredBut(line);
    }
}
