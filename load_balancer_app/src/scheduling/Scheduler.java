public interface Scheduler {
    void submit(Job job);
    Job takeNext() throws InterruptedException;
    int size();
    String name();
}