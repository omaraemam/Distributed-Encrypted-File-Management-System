import java.util.Comparator;
import java.util.concurrent.PriorityBlockingQueue;

public class SJNScheduler implements Scheduler {

    private final PriorityBlockingQueue<Job> pq =
            new PriorityBlockingQueue<>(11,
                    Comparator.<Job>comparingLong(j -> j.estimatedCost)
                            .thenComparingLong(j -> j.createdAtMillis));

    @Override
    public void submit(Job job) {
        pq.put(job);
    }

    @Override
    public Job takeNext() throws InterruptedException {
        return pq.take();
    }

    @Override
    public int size() {
        return pq.size();
    }

    @Override
    public String name() {
        return "SJN";
    }
}