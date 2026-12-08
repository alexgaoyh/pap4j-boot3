package cn.net.pap.example.portsadapters.adapter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端到端测试：HTTP → 入站端口 → 用例 → 出站端口 → 内存实现。
 */
@SpringBootTest
@AutoConfigureMockMvc
class TransferControllerTest {

    /**
     * MockMvc。
     */
    @Autowired
    private MockMvc mockMvc;

    /**
     * 转账成功，返回双方最新余额。
     *
     * @throws Exception 请求失败时抛出
     */
    @Test
    void shouldTransfer() throws Exception {
        mockMvc.perform(post("/accounts/send/{from}/{to}/{amount}", "A-1001", "A-2002", "100.00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fromAccountId").value("A-1001"))
                .andExpect(jsonPath("$.amount").value(100.00))
                .andExpect(jsonPath("$.fromBalance").isNumber())
                .andExpect(jsonPath("$.toBalance").isNumber());
    }

    /**
     * 余额不足 → 409。
     *
     * @throws Exception 请求失败时抛出
     */
    @Test
    void shouldReturnConflictWhenBalanceIsNotEnough() throws Exception {
        mockMvc.perform(post("/accounts/send/{from}/{to}/{amount}", "A-1001", "A-2002", "99999999.00"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_BALANCE"));
    }

    /**
     * 金额非正 → 400。
     *
     * @throws Exception 请求失败时抛出
     */
    @Test
    void shouldReturnBadRequestWhenAmountInvalid() throws Exception {
        mockMvc.perform(post("/accounts/send/{from}/{to}/{amount}", "A-1001", "A-2002", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    /**
     * 账户不存在 → 400。
     *
     * @throws Exception 请求失败时抛出
     */
    @Test
    void shouldReturnBadRequestWhenAccountMissing() throws Exception {
        mockMvc.perform(post("/accounts/send/{from}/{to}/{amount}", "A-1001", "NOT-EXIST", "1.00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }
}
