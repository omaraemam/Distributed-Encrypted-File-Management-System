public class SchedulerDemo {

    public static void run(JobSystem jobSystem) {
        System.out.println("\n=== [DEMO] Submitting demo jobs (mix costs/priorities) ===");

        jobSystem.submit(new Job(null, JobType.UPLOAD,   "omar",  "big_video.mp4",  3000000, 1, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.DELETE,   "omar",  "old_tmp.bin",     200000, 3, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.DOWNLOAD, "omar",  "report.pdf",      400000, 2, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.UPLOAD,   "omar",  "small.png",       150000, 2, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.DOWNLOAD, "omar",  "dataset.csv",    1200000, 1, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.DELETE,   "admin", "danger.tmp",      100000, 5, "gui/files/response"));
        jobSystem.submit(new Job(null, JobType.UPLOAD,   "omar",  "mid.zip",         800000, 2, "gui/files/response"));

        System.out.println("=== [DEMO] Submitted. Watch dispatch + worker logs ===\n");
    }
}