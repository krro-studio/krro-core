package top.kzre.krro.core.data;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link IDataOwnship} 的<b>方便基类型</b>：一个引用计数实现，用户自己管
 * 数据形态，把非托管资源装进子类并注册进值树即可。
 *
 * <p>计数初值 1 = 数据产生时所有权归创建者（session）。{@code shared()}
 * 只在向 DBManager 提交的同步交接点调用一次；{@code release()} 由
 * 「manager 写盘消费完」与「session 在 diff 中丢弃旧值」两处各归还一次。
 * 归零时回调 {@link #onRelease()}，实现在那里释放池化数据 / 句柄 / 堆外缓冲。
 *
 * <p>并发：{@code AtomicInteger} 保证 session 侧 CAS 替换与 manager 侧
 * 异步消费的置位不丢；{@code onRelease} 只在 {@code decrementAndGet() == 0}
 * 的那一次触发，天然恰好一次。{@code isReleased()} 是 {@code <= 0} 的判据。
 * 归零后再 {@code release()} 抛 {@link IllegalStateException}，把多归还
 * 显式暴露而不是静默吞掉——这是违约，不是要擦屁股的情况。
 *
 * <p><b>使用约定</b>：不要在 {@code isReleased()} 为真后调用 {@code shared()}，
 * 本类不做「复活」保护（见 {@link IDataOwnship}：{@code shared()} 只有一个
 * 时机，不会发生在释放之后）。子类可自由添加 {@code data()} / {@code get()}
 * 之类的取值方法，接口不声明、框架不读取。
 */
public abstract class AbstractDataOwnship implements IDataOwnship {

    private final AtomicInteger counter = new AtomicInteger(1);

    @Override
    public void shared() {
        if (counter.getAndIncrement() < 0) {
            counter.decrementAndGet();
            throw new IllegalStateException("data already released");
        }
    }

    @Override
    public void release() {
        int i = counter.decrementAndGet();
        if (i == 0) {
            onRelease();
        }
        if (i < 0) {
            throw new IllegalStateException("data already released");
        }
    }

    /** 计数归零时触发：释放非托管资源，恰好一次。 */
    protected abstract void onRelease();

    @Override
    public boolean isReleased() {
        return counter.get() <= 0;
    }
}
