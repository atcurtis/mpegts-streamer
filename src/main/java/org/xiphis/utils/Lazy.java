package org.xiphis.utils;

import java.util.Objects;
import java.util.function.Supplier;

public class Lazy<T> implements Supplier<T> {

    public static <T> Lazy<T> of(Supplier<T> source) {
        return new Lazy<>(Objects.requireNonNull(source));
    }

    public static <T> Lazy<T> of(T source) {
        return new Lazy<>(Objects.requireNonNull(source));
    }

    private volatile Cancellable<T> supplier;

    private Lazy(T source) {
        supplier = new Cancellable<T>() {
            @Override
            public T get() {
                return source;
            }
        };
    }
    private Lazy(Supplier<T> source) {
        //noinspection NonAtomicOperationOnVolatileField
        supplier = new Cancellable<>() {

            @Override
            public synchronized T get() {
                if (this == supplier) {
                    T value = Objects.requireNonNull(source.get());
                    supplier = () -> value;
                    return value;
                }
                return supplier.get();
            }

            @Override
            public synchronized boolean cancel() {
                if (this == supplier) {
                    supplier = new Cancellable<T>() {
                        @Override
                        public T get() {
                            return null;
                        }

                        @Override
                        public boolean isCancelled() {
                            return true;
                        }
                    };
                    return true;
                }
                return false;
            }

            @Override
            public boolean isCancelled() {
                Cancellable<T> supplier = Lazy.this.supplier;
                return this != supplier && supplier.isCancelled();
            }
        };
    }

    @Override
    public T get() {
        return supplier.get();
    }

    public boolean cancel() {
        return supplier.cancel();
    }

    private interface Cancellable<T> extends Supplier<T> {
        default boolean cancel() {
            return false;
        }

        default boolean isCancelled() {
            return false;
        }
    }
}
