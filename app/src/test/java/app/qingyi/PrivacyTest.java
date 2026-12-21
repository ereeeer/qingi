package app.qingyi;

import app.qingyi.capture.Privacy;
import org.junit.Test;
import static org.junit.Assert.*;

public class PrivacyTest {
    @Test public void rejectHighRiskPagesAndPrivateStrings() {
        for (String text : new String[]{"请输入验证码", "Sign in", "One-time code",
                "Credit card number", "Your password", "支付方式"})
            assertTrue(text,Privacy.protectedPage(text));
        for (String text : new String[]{"me@example.org","https://example.org","Token 888888",
                "这是中文", "Call 123-456-7890", "API key example"})
            assertFalse(text,Privacy.candidate(text));
        assertTrue(Privacy.candidate("The clock began to chime."));
        assertTrue(Privacy.excluded("org.example.bank.mobile"));
        assertFalse(Privacy.excluded("org.example.books"));
    }
}
