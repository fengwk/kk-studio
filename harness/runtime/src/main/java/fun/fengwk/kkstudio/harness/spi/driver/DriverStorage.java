package fun.fengwk.kkstudio.harness.spi.driver;

/** Transaction-bound private storage view for one Driver. */
@FunctionalInterface
public interface DriverStorage {

  <T> T privateStorage(Class<T> storageType);
}
