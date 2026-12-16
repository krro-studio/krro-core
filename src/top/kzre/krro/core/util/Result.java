package top.kzre.krro.core.util;

import java.util.Objects;
import java.util.Optional;

/**
 * 通用结果容器：成功携带一个非 null 的载荷值，失败携带一个 {@link Throwable}。
 *
 * <p><b>直接作为 API 的返回类型暴露</b>：{@code Result<Xxxx>} 里的
 * {@code Xxxx} 是纯数据类，只装成功载荷；成功 / 失败 / 异常三态由本容器
 * 表达，调用方直接用 {@link #isSuccess()} / {@link #getException()} /
 * {@link #getValue()} 观测。<b>不在容器外面再包一层结果类</b>，也不在
 * 数据类里转发一遍 {@code isSuccess} / {@code getError}。
 *
 * <p>构造器私有，只走 {@link #success(Object)} / {@link #failure(Throwable)}。
 * 失败态 {@link #getValue()} 为空、{@link #getException()} 给出底层故障；
 * 底层故障原样保留，不包装、不静默降级。
 *
 * <p><b>失败但不带异常是合法态</b>：{@code failure(null)} 的
 * {@code isSuccess()} 为 false、{@code getException()} 为 null，用于
 * 「无变化」这类空操作拒绝，不是故障。
 */
public final class Result<T> {
    private final Object value;

    private Result(Object value) {
        this.value = value;
    }

    @SuppressWarnings("unchecked")
    public Optional<T> getValue() {
        if (value instanceof Failure) {
            return Optional.empty();
        }
        return Optional.of((T) value);
    }

    public Throwable getException() {
        if (value instanceof Failure) {
            return ((Failure) value).exception;
        }
        return null;
    }

    public boolean isSuccess() {
        return !(value instanceof Failure);
    }

    public boolean isFailure() {
        return value instanceof Failure;
    }

    private static final class Failure {
        final Throwable exception;

        Failure(Throwable exception) {
            this.exception = exception;
        }
    }

    public static <T> Result<T> success(T value) {
        return new Result<>(Objects.requireNonNull(value, "Result value cannot be null"));
    }

    public static <T> Result<T> failure(Throwable exception) {
        return new Result<>(new Failure(exception));
    }
}
