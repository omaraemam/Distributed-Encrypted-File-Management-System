import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class JobSystem {

    private final Scheduler scheduler;
    private final JobRegistry registry;
    private final JobProcessor processor;

    private final ExecutorService workers;
    private final Thread dispatcher;
    private volatile boolean running = true;

    public JobSystem(Scheduler scheduler, JobProcessor processor, int workerCount) {
        this.scheduler = scheduler;
        this.registry = new JobRegistry();
        this.processor = processor;
        this.workers = Executors.newFixedThreadPool(workerCount);

        this.dispatcher = new Thread(this::dispatchLoop, "LB-Dispatcher");
        this.dispatcher.start();

        System.out.println("[JOBSYS] Started | scheduler=" + scheduler.name() + " | workers=" + workerCount);
    }

    public String submit(Job job) {
        JobRecord rec = new JobRecord(job);
        registry.put(rec);
        scheduler.submit(job);

        System.out.println("[QUEUE] Submit | jobId=" + job.jobId +
                " corr=" + job.correlationId +
                " type=" + job.type +
                " cost=" + job.estimatedCost +
                " prio=" + job.priority +
                " user=" + job.user +
                " file=" + job.fileName +
                " | sched=" + scheduler.name() +
                " | qSize=" + scheduler.size());

        return job.jobId;
    }

    public JobRecord status(String jobId) {
        return registry.get(jobId);
    }

    public void shutdown() {
        running = false;
        dispatcher.interrupt();
        workers.shutdown();
    }

    private void dispatchLoop() {
        while (running) {
            try {
                Job job = scheduler.takeNext();

                JobRecord rec = registry.get(job.jobId);
                if (rec != null) {
                    rec.status = JobStatus.DISPATCHED;
                    rec.dispatchedAt = Instant.now();
                }

                System.out.println("[SCHED-" + scheduler.name() + "] Dispatch | jobId=" + job.jobId +
                        " type=" + job.type +
                        " cost=" + job.estimatedCost +
                        " prio=" + job.priority +
                        " | qSize=" + scheduler.size());

                workers.submit(() -> runJob(job));

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.out.println("[JOBSYS] Dispatcher error: " + e.getMessage());
            }
        }
    }

    private void runJob(Job job) {
        JobRecord rec = registry.get(job.jobId);

        if (rec != null) {
            rec.status = JobStatus.RUNNING;
            rec.startedAt = Instant.now();
            rec.workerThread = Thread.currentThread().getName();
        }

        long start = System.currentTimeMillis();
        System.out.println("[WORKER] Start | jobId=" + job.jobId + " on=" + Thread.currentThread().getName());

        try {
            JobResult result = processor.process(job);
            long dur = System.currentTimeMillis() - start;

            if (rec != null) {
                rec.status = JobStatus.COMPLETED;
                rec.finishedAt = Instant.now();
                rec.result = result;
            }

            System.out.println("[WORKER] Done  | jobId=" + job.jobId +
                    " ok=true durMs=" + dur +
                    " msg=\"" + result.message + "\"");

        } catch (Exception ex) {
            long dur = System.currentTimeMillis() - start;

            if (rec != null) {
                rec.status = JobStatus.FAILED;
                rec.finishedAt = Instant.now();
                rec.errorMessage = ex.getMessage();
                rec.result = new JobResult(false, "FAILED: " + ex.getMessage());
            }

            System.out.println("[WORKER] Done  | jobId=" + job.jobId +
                    " ok=false durMs=" + dur +
                    " err=\"" + ex.getMessage() + "\"");
        }
    }
}