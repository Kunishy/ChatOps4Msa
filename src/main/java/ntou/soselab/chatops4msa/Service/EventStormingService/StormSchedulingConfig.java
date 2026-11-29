package ntou.soselab.chatops4msa.Service.EventStormingService;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on @Scheduled for EventStorming: board polling while people brainstorm (every 20 s)
 * and the daily reminder to owners (09:00).
 */
@Configuration
@EnableScheduling
public class StormSchedulingConfig {
}
