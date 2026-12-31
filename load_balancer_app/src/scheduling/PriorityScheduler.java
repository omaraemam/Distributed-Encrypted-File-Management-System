import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

public class PriorityScheduler implements Scheduler {

    private static final long AGING_STEP_MS = 2000; // every 2s waiting -> +1 effective prio
    private final LinkedBlockingQueue<Job> q = new LinkedBlockingQueue<>();

    @Override
    public void submit(Job job) {
        q.offer(job);
    }

    @Override
    public Job takeNext() throws InterruptedException {
        Job first = q.take(); // block until one exists

        List<Job> all = new ArrayList<>();
        all.add(first);
        q.drainTo(all);

        long now = System.currentTimeMillis();

        Job best = all.get(0);
        long bestScore = score(best, now);

        for (int i = 1; i < all.size(); i++) {
            Job j = all.get(i);
            long s = score(j, now);
            if (s > bestScore) {
                best = j;
                bestScore = s;
            } else if (s == bestScore) {
                if (j.createdAtMillis < best.createdAtMillis) {
                    best = j;
                    bestScore = s;
                }
            }
        }

        for (Job j : all) {
            if (j != best) q.offer(j);
        }
        return best;
    }

    private long score(Job j, long nowMs) {
        long waited = Math.max(0, nowMs - j.createdAtMillis);
        long boost = waited / AGING_STEP_MS;
        return (long) j.priority + boost;
    }

    @Override
    public int size() {
        return q.size();
    }

    @Override
    public String name() {
        return "PRIORITY(+AGING)";
    }
}