package ntou.soselab.chatops4msa.Service.DiscordService;

import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;

import java.util.concurrent.Callable;

/**
 * Where ChatOps output goes for the work running on this thread. Normally the ChatOps channel; while a capability
 * started in a private message runs, that private message, so the answer comes back where it was asked.
 * Work a capability hands to another thread must be wrapped with {@link #carry} to keep the same place.
 */
public final class ReplyChannel {

    private static final ThreadLocal<MessageChannel> current = new ThreadLocal<>();

    private ReplyChannel() {
    }

    /** The private message to answer in, or null for the ChatOps channel. */
    public static MessageChannel get() {
        return current.get();
    }

    /** channel null: the ChatOps channel. Always pair with {@link #clear()} in a finally block. */
    public static void set(MessageChannel channel) {
        if (channel == null) current.remove();
        else current.set(channel);
    }

    public static void clear() {
        current.remove();
    }

    /** The task, answering in the same place as the thread that hands it over. */
    public static Runnable carry(Runnable task) {
        MessageChannel channel = current.get();
        if (channel == null) return task;
        return () -> {
            current.set(channel);
            try {
                task.run();
            } finally {
                current.remove();
            }
        };
    }

    public static <V> Callable<V> carry(Callable<V> task) {
        MessageChannel channel = current.get();
        if (channel == null) return task;
        return () -> {
            current.set(channel);
            try {
                return task.call();
            } finally {
                current.remove();
            }
        };
    }
}
