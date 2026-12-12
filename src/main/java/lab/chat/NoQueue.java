package lab.chat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Step 6, option "none": what steps 2-5 did. Every run gets its own thread at once, which waits
 * for a free GPU slot of <b>this</b> instance, as long as it takes. Nothing is ever refused.
 *
 * <p>The waiting line is hidden in this app's memory: another instance with idle slots cannot
 * help, and a restart forgets every run that was still waiting.
 */
@Component
@ConditionalOnProperty(name = "lab.chat.queue", havingValue = "none")
class NoQueue implements RunQueue {

    private final RunWorker worker;
    // One cheap virtual thread per run being generated or waiting for a slot.
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    NoQueue(RunWorker worker) {
        this.worker = worker;
    }

    @Override
    public boolean offer(long runId) {
        threads.submit(() -> worker.run(runId));
        return true;
    }
}
