package com.tungsten.fclcore.mod;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** One incoming archive, one installation. Never reuse a digest from another attempt or the user's disk. */
public final class OverrideHashes {
    private final ConcurrentHashMap<String, FutureTask<String>> entries = new ConcurrentHashMap<>();

    String read(String directory, String relative, Callable<String> hash) throws IOException {
        String path = directory + '/' + relative;
        FutureTask<String> fresh = new FutureTask<>(hash);
        FutureTask<String> job = entries.putIfAbsent(path, fresh);
        if (job == null) {
            job = fresh;
            // The open zip filesystem belongs to this caller. Do the read here, then notify any waiter.
            fresh.run();
        }
        try {
            return job.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IOException(cause);
        }
    }
}
