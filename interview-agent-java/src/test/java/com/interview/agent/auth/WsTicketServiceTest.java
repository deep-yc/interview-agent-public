package com.interview.agent.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WsTicketServiceTest {

    @Test
    @DisplayName("签发的票据只能消费一次")
    void consume_onceOnly() {
        WsTicketService service = new WsTicketService(60);

        String ticket = service.issue("alice");

        assertEquals("alice", service.consume(ticket));
        assertNull(service.consume(ticket), "同一张票据不应能二次使用");
    }

    @Test
    @DisplayName("不存在的票据返回 null")
    void consume_unknown() {
        WsTicketService service = new WsTicketService(60);
        assertNull(service.consume("not-a-ticket"));
        assertNull(service.consume(null));
        assertNull(service.consume("  "));
    }

    @Test
    @DisplayName("过期票据不可用")
    void consume_expired() {
        WsTicketService service = new WsTicketService(60);
        service.putExpired("expired-ticket", "bob");
        assertNull(service.consume("expired-ticket"));
    }

    @Test
    @DisplayName("每次签发的票据不同")
    void issue_generatesDistinctTickets() {
        WsTicketService service = new WsTicketService(60);
        assertNotEquals(service.issue("alice"), service.issue("alice"));
    }
}
