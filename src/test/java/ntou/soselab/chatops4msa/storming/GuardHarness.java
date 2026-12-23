package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import net.dv8tion.jda.api.entities.channel.Channel;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommandListener;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormThreadGuard;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.*;

/**
 * The refactor's new pieces: which ids belong to EventStorming (so the ChatOps ButtonListener leaves them alone),
 * Press reading ids the same way the old positional code did, the in-thread command guard, and the thread name.
 * usage: GuardHarness dataDir
 */
public class GuardHarness {

    static void run() throws Exception {
        String dataDir = Bench.dataDir("guard");
        System.out.println("=== 1. ids the ChatOps ButtonListener must leave alone ===");
        for (String id : List.of("st:ab12:next:BP_GAPS", "str:yes:1234abcd", "str:no:1234abcd", "stm:ab12:bf:write",
                "stj:ab12", "std:ab12", "sts:ab12", "stt:ab12:p1:merge"))
            check(StormIds.owns(id), "EventStorming id " + id);
        for (String id : Arrays.asList("start", "storm", "stx:1", "s:1", "", null, "approve", "st", "abc:st:1"))
            check(!StormIds.owns(id), "not EventStorming: " + id);

        System.out.println("\n=== 2. Press reads ids like the old parts[] code ===");
        List<String> ids = List.of(
                "st:s1:p:pr1:merge", "st:s1:p:pr1", "st:s1:p",
                "st:s1:tl:pr1:q:0:2", "st:s1:tl:pr1:q:3", "st:s1:tl:pr1:q", "st:s1:tl:pr1:apply", "st:s1:tl:pr1:cancel",
                "st:s1:fl:f1:q:1:0", "st:s1:fl:f1:apply", "st:s1:fl:f1:skip",
                "st:s1:cv:c1:r:2:y", "st:s1:cv:c1:t:HIGH", "st:s1:cv:c1:z:SMALL", "st:s1:cv:c1:apply",
                "st:s1:grp:g1:accept", "st:s1:bf:move:3", "st:s1:next:BP_GAPS", "st:s1:mode:NOVICE", "st:s1:vote:x9",
                "st:s1:expand", "st:s1:riskall", "st:s1:oi:o1:claim", "st:s1:cf:2", "st:s1:end:wait");
        for (String id : ids) {
            String[] parts = id.split(":");
            Press b = Press.of(parts);
            check(Objects.equals(b.questionPrefix(), oldPrefix(parts)), "prefix of " + id + " → " + b.questionPrefix());
            check(b.sessionId().equals(parts[1]) && b.action().equals(parts.length > 2 ? parts[2] : ""), "session and action of " + id);
            boolean argsMatch = true;
            for (int i = 3; i < parts.length; i++) argsMatch &= b.arg(i - 3).equals(parts[i]);
            check(argsMatch && b.arg(parts.length - 3).isEmpty(), "args of " + id + " (and a missing one reads as \"\")");
        }
        Press bad = Press.of("st:s1:bf:move:x");
        check(bad.intArg(1, 0) == 0 && Press.of("st:s1:tl:p:q:7:1").intArg(2, -1) == 7, "intArg parses, else the fallback");
        check(Press.of("st:s1:mode:NOVICE").isToggle() && Press.of("st:s1:vote:x").isToggle() && !Press.of("st:s1:next:X").isToggle(),
                "mode and vote are the toggles");
        Session fake = new Session();
        fake.id = "s1";
        check(StormIds.button(fake, "p", "pr1", "keep").equals("st:s1:p:pr1:keep") && StormIds.modal(fake, "bf", "write").equals("stm:s1:bf:write")
                && StormIds.menu(StormIds.SEGMENT_MENU, fake).equals("sts:s1") && StormIds.menu(StormIds.TIMELINE_MENU, fake, "p1", "split").equals("stt:s1:p1:split"),
                "ids are built as before");

        System.out.println("\n=== 3. in a storming thread only /storming (and Miro) runs ===");
        StandardEnvironment env = Bench.env(dataDir);
        StormStore store = ResetHarness.load(env);
        Session open = new Session();
        open.id = "g-open";
        open.threadId = "900";
        open.step = Step.BP_GAPS;
        open.stage = Stage.BIG_PICTURE;
        store.save(open);
        Session closed = new Session();
        closed.id = "g-closed";
        closed.threadId = "901";
        closed.step = Step.CLOSED;
        closed.stage = Stage.BIG_PICTURE;
        store.save(closed);
        StormThreadGuard guard = new StormThreadGuard(store);
        check(guard.isStormingThread(channel("900", ChannelType.GUILD_PUBLIC_THREAD)), "the thread of an open session");
        check(guard.isStormingThread(channel("901", ChannelType.GUILD_PUBLIC_THREAD)), "the thread of a closed session (still the meeting's record)");
        check(!guard.isStormingThread(channel("902", ChannelType.GUILD_PUBLIC_THREAD)), "another thread is not");
        check(!guard.isStormingThread(channel("900", ChannelType.TEXT)), "a text channel is not (even with the same id)");
        check(!guard.isStormingThread(null), "no channel");
        for (String name : List.of("storming", "miro_connect", "miro_disconnect"))
            check(StormThreadGuard.allowedInThread(name), "/" + name + " runs in a storming thread");
        for (String name : List.of("get", "set", "check_all_subscription", "unsubscribe_all_capability", "storm", "timeline"))
            check(!StormThreadGuard.allowedInThread(name), "/" + name + " is turned away in a storming thread");

        System.out.println("\n=== 4. thread name ===");
        Field f = StormCommandListener.class.getDeclaredField("THREAD_PREFIX");
        f.setAccessible(true);
        check("storming-".equals(f.get(null)), "new threads are named storming-{name}");
    }

    /** The listener's prefix logic before the refactor, copied as it was. */
    static String oldPrefix(String[] parts) {
        String sid = parts[1];
        return parts.length > 3 && "p".equals(parts[2]) ? "st:" + sid + ":p:" + parts[3] + ":"
                : parts.length > 5 && "tl".equals(parts[2]) && "q".equals(parts[4]) ? "st:" + sid + ":tl:" + parts[3] + ":q:" + parts[5] + ":"
                : parts.length > 5 && "fl".equals(parts[2]) && "q".equals(parts[4]) ? "st:" + sid + ":fl:" + parts[3] + ":q:" + parts[5] + ":"
                : parts.length > 5 && "cv".equals(parts[2]) && "r".equals(parts[4]) ? "st:" + sid + ":cv:" + parts[3] + ":r:" + parts[5] + ":"
                : null;
    }

    static Channel channel(String id, ChannelType type) {
        return (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class[]{Channel.class}, (p, method, args) -> switch (method.getName()) {
            case "getId" -> id;
            case "getIdLong" -> Long.parseLong(id);
            case "getType" -> type;
            case "toString" -> "Channel(" + id + ")";
            case "hashCode" -> id.hashCode();
            case "equals" -> p == args[0];
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}
