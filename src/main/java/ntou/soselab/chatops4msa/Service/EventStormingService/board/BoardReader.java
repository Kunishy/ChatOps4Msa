package ntou.soselab.chatops4msa.Service.EventStormingService.board;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Link;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the Miro board of a session with the facilitator's token and turns it into plain stickies.
 * Frames whose title contains 停車場 (parking lot) or 答案 (answer key) are skipped by the checks.
 */
@Component
public class BoardReader {

    private final MiroClient miro;
    private final MiroTokenStore tokens;

    public BoardReader(MiroClient miro, MiroTokenStore tokens) {
        this.miro = miro;
        this.tokens = tokens;
    }

    /** Title prefix of the frames the bot draws Aggregate Design Canvases in; the sticky copies there are not read. */
    public static final String CANVAS_FRAME = "Aggregate Design Canvas：";
    /** Title prefix of the frames the bot draws Process Modelling flow diagrams in (shapes only, never read). */
    public static final String FLOW_FRAME = "流程圖：";

    /** The facilitator's Miro token, or null when they have not run /miro_connect since the bot started. */
    public String token(Session session) {
        return tokens.get(session.facilitatorId);
    }

    public BoardSnapshot read(Session session) {
        String token = token(session);
        if (token == null) throw new IllegalStateException("主持人還沒有連線 Miro，請先跑 /miro_connect。");

        Map<String, String> frameTitles = new HashMap<>();
        Map<String, Frame> frames = new HashMap<>();
        for (JSONObject frame : miro.listItems(token, session.boardId, "frame")) {
            String title = stripHtml(frame.optJSONObject("data") == null ? "" : frame.getJSONObject("data").optString("title"));
            frameTitles.put(frame.optString("id"), title);
            JSONObject pos = frame.optJSONObject("position");
            JSONObject geo = frame.optJSONObject("geometry");
            frames.put(frame.optString("id"), new Frame(frame.optString("id"), title,
                    pos == null ? 0 : pos.optDouble("x", 0), pos == null ? 0 : pos.optDouble("y", 0),
                    geo == null ? 0 : geo.optDouble("width", 0), geo == null ? 0 : geo.optDouble("height", 0)));
        }

        // a session working in a frame the bot made reads only that frame (the rest is the earlier session's wall);
        // if someone deleted the frame, the whole board again
        String only = session.workFrameId != null && frames.containsKey(session.workFrameId) ? session.workFrameId : null;
        List<Sticky> stickies = new ArrayList<>();
        List<Sticky> parked = new ArrayList<>();
        for (JSONObject item : miro.listItems(token, session.boardId, "sticky_note")) {
            Sticky s = toSticky(item);
            String frameTitle = s.parentFrameId == null ? "" : frameTitles.getOrDefault(s.parentFrameId, "");
            if (frameTitle.contains("停車場") || frameTitle.toLowerCase().contains("parking")) parked.add(s);
            // the copies on an Aggregate Design Canvas are not part of the wall
            else if (!frameTitle.contains("答案") && !frameTitle.startsWith(CANVAS_FRAME) && !frameTitle.startsWith(FLOW_FRAME) && (only == null || only.equals(s.parentFrameId)))
                stickies.add(s);
        }

        Set<String> kept = new HashSet<>();
        stickies.forEach(s -> kept.add(s.id));
        List<Link> links = new ArrayList<>();
        for (JSONObject c : miro.listConnectors(token, session.boardId)) {
            Link link = new Link();
            link.id = c.optString("id");
            link.fromId = c.optJSONObject("startItem") == null ? null : c.getJSONObject("startItem").optString("id");
            link.toId = c.optJSONObject("endItem") == null ? null : c.getJSONObject("endItem").optString("id");
            if (link.fromId != null && link.toId != null
                    && (only == null || (kept.contains(link.fromId) && kept.contains(link.toId)))) links.add(link);
        }

        String parkingFrameId = frameTitles.entrySet().stream()
                .filter(e -> e.getValue().contains("停車場") || e.getValue().toLowerCase().contains("parking"))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        return new BoardSnapshot(stickies, parked, links, parkingFrameId, frames);
    }

    /** The texts on the board (phase titles and such); empty when Miro does not give them. */
    public List<BoardText> texts(Session session) {
        List<BoardText> out = new ArrayList<>();
        try {
            for (JSONObject item : miro.listItems(token(session), session.boardId, "text")) {
                JSONObject data = item.optJSONObject("data"), pos = item.optJSONObject("position"), geo = item.optJSONObject("geometry"),
                        parent = item.optJSONObject("parent");
                if (data == null || pos == null) continue;
                List<String> lines = Arrays.stream(data.optString("content").split("(?i)</p>|<br\\s*/?>"))
                        .map(BoardReader::stripHtml).filter(x -> !x.isEmpty()).toList();
                if (!lines.isEmpty()) out.add(new BoardText(lines, parent == null ? null : parent.optString("id", null),
                        pos.optDouble("x", 0), geo == null ? 0 : geo.optDouble("width", 0)));
            }
        } catch (MiroClient.MiroApiException e) {
            System.out.println("[Storm] could not read the texts on the board: " + e.getMessage());
        }
        return out;
    }

    static Sticky toSticky(JSONObject item) {
        Sticky s = new Sticky();
        s.id = item.optString("id");
        JSONObject data = item.optJSONObject("data");
        s.text = stripHtml(data == null ? "" : data.optString("content"));
        JSONObject style = item.optJSONObject("style");
        s.color = style == null ? "" : style.optString("fillColor");
        JSONObject pos = item.optJSONObject("position");
        if (pos != null) {
            s.x = pos.optDouble("x", 0);
            s.y = pos.optDouble("y", 0);
        }
        JSONObject geometry = item.optJSONObject("geometry");
        s.width = geometry == null ? 0 : geometry.optDouble("width", 0);
        s.height = geometry == null ? 0 : geometry.optDouble("height", 0);
        JSONObject createdBy = item.optJSONObject("createdBy");
        s.authorMiroId = createdBy == null ? null : createdBy.optString("id", null);
        JSONObject parent = item.optJSONObject("parent");
        s.parentFrameId = parent == null ? null : parent.optString("id", null);
        s.type = typeOf(s.color);
        return s;
    }

    /** Color convention of this project (see the Big Picture assist document). */
    public static StickyType typeOf(String color) {
        if (color == null) return StickyType.OTHER;
        return switch (color) {
            case "orange" -> StickyType.EVENT;
            case "blue", "light_blue", "dark_blue", "cyan" -> StickyType.COMMAND;
            case "yellow" -> StickyType.ACTOR;
            case "light_yellow" -> StickyType.EXTERNAL;
            case "violet" -> StickyType.POLICY;
            case "green", "light_green", "dark_green" -> StickyType.READ_MODEL;
            case "pink", "light_pink", "red" -> StickyType.HOTSPOT;
            default -> StickyType.OTHER;
        };
    }

    /**
     * Miro returns HTML such as &lt;p&gt;text&lt;/p&gt; and writes full-width punctuation as numeric entities
     * (「？」 comes back as &amp;#xff1f;); compare and store plain text only.
     */
    public static String stripHtml(String html) {
        if (html == null) return "";
        String text = html.replaceAll("(?i)<br\\s*/?>", " ").replaceAll("<[^>]+>", "");
        text = decodeNumericEntities(text)
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
        return text.replaceAll("\\s+", " ").trim();
    }

    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);");

    private static String decodeNumericEntities(String text) {
        Matcher m = NUMERIC_ENTITY.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String code = m.group(1);
            int cp;
            try {
                cp = code.startsWith("x") ? Integer.parseInt(code.substring(1), 16) : Integer.parseInt(code);
            } catch (NumberFormatException e) {
                cp = -1;
            }
            String decoded = Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : m.group();
            m.appendReplacement(out, Matcher.quoteReplacement(decoded));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** A frame: position is its center on the board; children's positions are relative to its top-left corner. */
    public record Frame(String id, String title, double x, double y, double width, double height) {
    }

    /** A text on the board; x is its center, relative to the frame it is in. */
    public record BoardText(List<String> lines, String frameId, double x, double width) {
        public String firstLine() {
            return lines.get(0);
        }

        /** Written above a phase of the timeline by the bot: 「1. 職缺需求與建立」 and, on the next line, its start and end. */
        public boolean isPhaseTitle() {
            return firstLine().matches("\\d+\\. .+");
        }

        public double left() {
            return x - width / 2;
        }
    }

    public record BoardSnapshot(List<Sticky> stickies, List<Sticky> parked, List<Link> links, String parkingFrameId,
                                Map<String, Frame> frames) {
        public List<Sticky> ofType(StickyType type) {
            return stickies.stream().filter(s -> s.type == type).toList();
        }

        public Optional<Sticky> byId(String id) {
            return stickies.stream().filter(s -> s.id.equals(id)).findFirst();
        }
    }
}
