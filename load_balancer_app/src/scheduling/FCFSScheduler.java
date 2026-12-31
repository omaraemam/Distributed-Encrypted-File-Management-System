import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

public class FCFSScheduler implements Scheduler {
    private final BlockingQueue<Job> q = new LinkedBlockingQueue<>();

    @Override
    public void submit(Job job) {
        q.offer(job);
    }

    @Override
    public Job takeNext() throws InterruptedException {
        return q.take();
    }

    @Override
    public int size() {
        return q.size();
    }

    @Override
    public String name() {
        return "FCFS";
    }
}