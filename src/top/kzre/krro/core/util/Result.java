package top.kzre.krro.core.util;

import java.util.Optional;

public final class Result<T> {
    private final Object value;

    private Result(Object value) {
        this.value = value;
    }

    @SuppressWarnings("unchecked")
    public Optional<T> getValue() {
        if (value instanceof Failure){
            return Optional.empty();
        }
        return Optional.of((T)value);
    }

    public Throwable getException() {
        if (value instanceof Failure){
            return ((Failure)value).exception;
        }
        return null;
    }

    public boolean isSuccess() {
        return !(value instanceof Failure);
    }

    public boolean isFailure() {
        return value instanceof Failure;
    }

    private final static class Failure {
        final Throwable exception;

         Failure(Throwable exception) {
            this.exception = exception;
        }
    }

    public static <T> Result<T> success(T value) {
        return new Result<>(value);
    }

    public static <T> Result<T> failure(Throwable exception) {
        return new Result<>(new Failure(exception));
    }
}
