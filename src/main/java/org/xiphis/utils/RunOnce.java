package org.xiphis.utils;

import java.util.Objects;

public class RunOnce implements Runnable {

    private volatile Runnable task;

    private static final Runnable NOP = () -> {};

    public static RunOnce of(Runnable task) {
        return new RunOnce(Objects.requireNonNull(task));
    }

    private RunOnce(Runnable runnable) {
        //noinspection NonAtomicOperationOnVolatileField
        task = new Runnable() {
            @Override
            public synchronized void run() {
                if (this == task) {
                    try {
                        runnable.run();
                    } finally {
                        task = NOP;
                    }
                }
            }
        };
    }

    @Override
    public void run() {
        task.run();
    }
}
