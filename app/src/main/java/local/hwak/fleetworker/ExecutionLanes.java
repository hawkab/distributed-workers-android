package local.hwak.fleetworker;

import java.util.LinkedHashSet;
import java.util.function.BooleanSupplier;

/** Holds already leased work at execution boundaries while the device is on battery.
 * Lease renewal and durable receipts run independently of this gate. */
final class ExecutionLanes {
    private final LinkedHashSet<Integer> executing = new LinkedHashSet<>();
    private volatile boolean single = true;
    synchronized void setSingle(boolean next) {
        if (single != next) { single = next; notifyAll(); }
    }
    synchronized void enter(int slot) { executing.add(slot); }
    synchronized void leave(int slot) { executing.remove(slot); notifyAll(); }
    synchronized void signal() { notifyAll(); }

    boolean cancelledOrAwait(int slot, BooleanSupplier cancelled) {
        if (!single) return cancelled.getAsBoolean();
        synchronized (this) {
            while (single && !cancelled.getAsBoolean() && !executing.isEmpty()
                    && executing.iterator().next() != slot) {
                try { wait(); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return true; }
            }
            return cancelled.getAsBoolean();
        }
    }
}
