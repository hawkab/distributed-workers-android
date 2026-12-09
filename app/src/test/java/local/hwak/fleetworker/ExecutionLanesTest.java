package local.hwak.fleetworker;

import static org.junit.Assert.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class ExecutionLanesTest {
    @Test public void unplugSerializesHeldWorkAndWakeFollowsOwnerOrPower() throws Exception {
        ExecutionLanes lanes = new ExecutionLanes();
        lanes.setSingle(false);
        lanes.enter(1);
        lanes.enter(0);
        assertFalse(lanes.cancelledOrAwait(0,()->false));
        lanes.setSingle(true);
        assertFalse(lanes.cancelledOrAwait(1,()->false));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            for (int step=0; step<3; step++) {
                lanes.setSingle(true);
                CountDownLatch waiting = new CountDownLatch(1);
                AtomicBoolean cancel = new AtomicBoolean();
                Future<Boolean> result = executor.submit(() -> lanes.cancelledOrAwait(0, () -> {
                    waiting.countDown();
                    return cancel.get();
                }));
                assertTrue(waiting.await(3,TimeUnit.SECONDS));
                assertFalse(result.isDone());
                if (step==0) lanes.setSingle(false);
                if (step==1) { cancel.set(true); lanes.signal(); }
                if (step==2) lanes.leave(1);
                assertEquals(step==1,result.get(3,TimeUnit.SECONDS));
            }
        } finally { executor.shutdownNow(); }
    }
}
