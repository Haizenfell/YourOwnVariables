package yov.api;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class YOVApiTest {
    private final AtomicInteger calls = new AtomicInteger();
    private final YOVApi api = (YOVApi) Proxy.newProxyInstance(YOVApi.class.getClassLoader(),
            new Class<?>[]{YOVApi.class}, (proxy, method, args) -> {
                if (method.getName().equals("getMaxValueBytes")) return 5;
                if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                BigDecimal amount = (BigDecimal) args[2];
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(
                        YOVOperationResult.success(method.getName(), amount.toPlainString(), Map.of()));
            });

    @Test
    void rejectInvalidAmountsBeforeDispatchingToAnyNumericMethod() {
        UUID id = UUID.randomUUID();
        assertTrue(api.addVariable(id, "x", "0".repeat(20000) + "2").join().failed());
        assertTrue(api.addVariable("Name", "x", "١٢٣").join().failed());
        assertTrue(api.remVariable(id, "x", "1.2.3").join().failed());
        assertTrue(api.remVariable("Name", "x", "000005").join().failed());
        assertEquals(0, calls.get());
    }

    @Test
    void validAmountsAtTheConfiguredBoundaryAreDispatchedExactlyOnce() {
        UUID id = UUID.randomUUID();
        assertEquals("12.34", api.addVariable(id, "x", "12.34").join().value());
        assertEquals("2", api.addVariable("Name", "x", "00002").join().value());
        assertEquals("-1.25", api.remVariable(id, "x", "-1.25").join().value());
        assertEquals("0.1", api.remVariable("Name", "x", " 0.1 ").join().value());
        assertEquals(4, calls.get());
    }
}
