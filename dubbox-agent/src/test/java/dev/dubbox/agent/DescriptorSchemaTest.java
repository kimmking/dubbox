package dev.dubbox.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/** descriptor 解析：方法/流式标志、注释（SourceCodeInfo）、字段类型与注解。 */
class DescriptorSchemaTest {
    static byte[] resource(String name) {
        try (InputStream in = DescriptorSchemaTest.class.getResourceAsStream("/" + name)) {
            assertNotNull(in, "missing test resource " + name);
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Method method(Service svc, String name) {
        for (Method m : svc.methods()) if (m.name().equals(name)) return m;
        throw new AssertionError("no method " + name);
    }

    @Test void parsesOrderServiceFromDescriptorSet() {
        Service svc = DescriptorSchema.parse(resource("shop-orders.pb"), "shop.v1.OrderService");
        assertEquals("shop.v1.OrderService", svc.fullName());
        assertEquals("OrderService", svc.name());
        assertEquals("orders/v1/orders.proto", svc.sourceFile());
        assertEquals("订单服务：用于验证 Dubbox/1 路径、调用信封与 gRPC 生态互通。", svc.comment());
        assertEquals(5, svc.methods().size());

        Method get = method(svc, "GetOrder");
        assertTrue(get.unary());
        assertEquals("shop.v1.OrderService/GetOrder", svc.fullName() + "/" + get.name());
        assertEquals("shop.v1.OrderService.GetOrder", get.fullName());
        assertEquals("读取一笔订单。只读方法（safe），不要求幂等键。", get.comment());
        assertEquals(".shop.v1.GetOrderRequest", get.inputType());
        assertEquals(DescriptorSchema.IDEMPOTENCY_UNKNOWN, get.idempotencyLevel());

        Method watch = method(svc, "WatchOrders");
        assertTrue(watch.serverStreaming());
        assertFalse(watch.clientStreaming());
        assertFalse(watch.unary());

        Method chat = method(svc, "Chat");
        assertTrue(chat.clientStreaming() && chat.serverStreaming());

        assertTrue(method(svc, "CreateOrder").unary());
        assertTrue(method(svc, "Fail").unary());
    }

    @Test void parsesRequestFieldsWithCommentsAndJsonNames() {
        Service svc = DescriptorSchema.parse(resource("shop-orders.pb"), "shop.v1.OrderService");
        Message req = svc.message(".shop.v1.CreateOrderRequest");
        assertEquals("shop.v1.CreateOrderRequest", req.fullName());
        assertEquals(3, req.fields().size());

        Field qty = req.fieldByJsonName("qty");
        assertNotNull(qty);
        assertEquals("qty", qty.name());
        assertEquals(3, qty.number());
        assertEquals(DescriptorSchema.TYPE_INT32, qty.protoType());
        assertEquals("integer", qty.jsonType());
        assertEquals("数量，必须大于 0。", qty.comment());

        Field orderId = req.fieldByJsonName("orderId");
        assertNotNull(orderId);
        assertEquals("order_id", orderId.name());
        assertEquals("string", orderId.jsonType());
        assertEquals("订单号（同时作为幂等键的业务来源）。", orderId.comment());
    }

    @Test void parsesIdempotencyAnnotationEnumAndRepeatedFields() {
        Service svc = DescriptorSchema.parse(resource("inventory.pb"), "inventory.v1.InventoryService");
        assertEquals(5, svc.methods().size());
        assertEquals(DescriptorSchema.NO_SIDE_EFFECTS, method(svc, "GetStock").idempotencyLevel());
        assertEquals(DescriptorSchema.NO_SIDE_EFFECTS, method(svc, "StockReport").idempotencyLevel());
        assertEquals(DescriptorSchema.IDEMPOTENT, method(svc, "AdjustStock").idempotencyLevel());
        assertEquals(DescriptorSchema.IDEMPOTENCY_UNKNOWN, method(svc, "PurgeStock").idempotencyLevel());

        // 注解优先于命名约定：StockReport 名字不是读动词，但注解 NO_SIDE_EFFECTS → read
        assertEquals("read", AgentViews.methodKind(method(svc, "StockReport")));
        assertEquals("read", AgentViews.methodKind(method(svc, "GetStock")));
        assertEquals("write", AgentViews.methodKind(method(svc, "AdjustStock")));
        assertEquals("write", AgentViews.methodKind(method(svc, "PurgeStock")));
        assertEquals("read", AgentViews.methodKind(method(svc, "QueryStocks")));

        Message query = svc.message(".inventory.v1.QueryStocksRequest");
        Field skus = query.fieldByJsonName("skus");
        assertTrue(skus.repeated());
        assertEquals("string", skus.jsonType());
        Field level = query.fieldByJsonName("level");
        assertEquals(DescriptorSchema.TYPE_ENUM, level.protoType());
        assertEquals("string", level.jsonType());
        assertEquals(List.of("LEVEL_SUMMARY", "LEVEL_DETAIL"), level.enumValues());

        Message stock = svc.message(".inventory.v1.Stock");
        Field status = stock.fieldByJsonName("status");
        assertEquals(List.of("STATUS_IN_STOCK", "STATUS_OUT_OF_STOCK"), status.enumValues());
        assertTrue(stock.fieldByJsonName("tags").repeated());
    }

    @Test void unknownServiceFailsLoudly() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> DescriptorSchema.parse(resource("shop-orders.pb"), "shop.v1.NoSuchService"));
        assertTrue(e.getMessage().contains("service not found"));
    }
}