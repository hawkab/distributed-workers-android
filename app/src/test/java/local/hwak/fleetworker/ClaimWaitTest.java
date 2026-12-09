package local.hwak.fleetworker;
import org.junit.Test;
import static org.junit.Assert.*;
public class ClaimWaitTest {
 @Test public void batteryUsesConfirmedClaimsOrActiveLeaseForPresence() {
  long now=150_000;
  assertEquals(60_000,WorkerService.presenceInterval(true,false,now,now-20_000));
  assertEquals(60_000,WorkerService.presenceInterval(true,true,now,now-20_000));
  assertEquals(15_000,WorkerService.presenceInterval(false,false,now,now-20_000));
  assertEquals(15_000,WorkerService.presenceInterval(true,false,now,now-60_001));
  assertEquals(15_000,WorkerService.presenceInterval(true,false,1_000,0));
 }
 @Test public void recentTrafficDefersOnlyRedundantBatteryPresence() {
  assertEquals(110_000,WorkerService.deferPresence(100_000,50_000,200_000,true,false));
  assertEquals(103_000,WorkerService.deferPresence(100_000,90_000,103_000,true,false));
  assertEquals(100_000,WorkerService.deferPresence(100_000,30_000,200_000,true,false));
  assertEquals(100_000,WorkerService.deferPresence(100_000,90_000,200_000,true,true));
  assertEquals(100_000,WorkerService.deferPresence(100_000,90_000,200_000,false,false));
 }
 @Test public void controlRequestsShareTheFactoryOnlyWhilePlatformTrustIsTheSame() throws Exception {
  javax.net.ssl.SSLContext context=javax.net.ssl.SSLContext.getInstance("TLS");
  context.init(null,null,null);
  javax.net.ssl.SSLSocketFactory first=context.getSocketFactory();
  DirectTlsSockets wrapper=Api.controlTls(first);
  assertSame(wrapper,Api.controlTls(first));
  javax.net.ssl.SSLContext other=javax.net.ssl.SSLContext.getInstance("TLS");
  other.init(null,null,null);
  assertNotSame(wrapper,Api.controlTls(other.getSocketFactory()));
 }
 @Test public void honorsTheDurationActuallyAcceptedByTheGateway(){
  assertEquals(20,Api.appliedSeconds("wait=20"));
  assertEquals(50,Api.appliedSeconds("return=minimal, wait=50"));
  assertEquals(0,Api.appliedSeconds(null));
  assertEquals(0,Api.appliedSeconds("wait=0"));
  assertEquals(0,Api.appliedSeconds("return=minimal"));
  assertEquals(0,Api.appliedSeconds("wait=garbled"));
 }
 @Test public void batteryStandbyRequiresConsecutiveFullEmptyShortPolls(){
  assertEquals(0,WorkerService.quietBatteryDelay(1,20,20_500));
  assertEquals(0,WorkerService.quietBatteryDelay(2,20,2_000));
  assertEquals(0,WorkerService.quietBatteryDelay(2,50,50_500));
  assertEquals(20_000,WorkerService.quietBatteryDelay(2,20,20_500));
  assertEquals(0,WorkerService.quietBatteryDelay(2,20,61_000));
 }
}
