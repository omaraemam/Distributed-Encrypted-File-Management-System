public interface JobProcessor {
    JobResult process(Job job) throws Exception;
}