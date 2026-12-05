package lab.inference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Step 3: prints the fake GPUs' state every 2 s while anything is happening, so you can
 * watch the waiting line grow in Terminal 1 during a load test.
 */
@Component
class SlotMonitor {

    private static final Logger log = LoggerFactory.getLogger(SlotMonitor.class);

    private final FakeModel model;

    SlotMonitor(FakeModel model) {
        this.model = model;
    }

    @Scheduled(fixedRate = 2000)
    void report() {
        int busy = model.busy();
        int waiting = model.waiting();
        if (busy > 0 || waiting > 0) {
            log.info("GPU slots busy {}/{}, callers waiting {}", busy, model.totalSlots(), waiting);
        }
    }
}
