package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.runtime.MeteredCache;
import art.arcane.iris.generation.runtime.PreservationRegistry;
import art.arcane.iris.pack.loading.IrisData;

import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

final class IrisResources implements PreservationRegistry, AutoCloseable {
    private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    private final Set<ExecutorService> executors = ConcurrentHashMap.newKeySet();
    private final Set<WeakReference<MeteredCache>> caches = ConcurrentHashMap.newKeySet();

    @Override public void register(Thread thread) { threads.add(thread); }
    @Override public void register(ExecutorService executor) { executors.add(executor); }
    @Override public void registerCache(MeteredCache cache) { caches.add(new WeakReference<>(cache)); }

    @Override
    public void dereference() {
        IrisData.dereference();
        threads.removeIf(thread -> thread.getState() == Thread.State.TERMINATED);
        executors.removeIf(ExecutorService::isTerminated);
        caches.removeIf(reference -> {
            MeteredCache cache = reference.get();
            return cache == null || cache.isClosed();
        });
    }

    @Override
    public void close() {
        threads.forEach(Thread::interrupt);
        executors.forEach(ExecutorService::shutdownNow);
        threads.clear();
        executors.clear();
        caches.clear();
    }
}
