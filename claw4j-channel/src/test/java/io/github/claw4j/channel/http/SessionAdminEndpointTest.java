package io.github.claw4j.channel.http;

import java.util.ArrayList;
import java.util.List;

import io.github.claw4j.domain.port.SessionAdmin;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code PATCH} / {@code DELETE /api/sessions/{id}} 的对外形状。
 *
 * <p>判的是接口这一侧：状态码分不分得开、标题的空白与长度在哪一层被拒、没装配写入口时
 * 端点还在不在。归属判定本身在 {@code SessionAdmin} 的实现里——两处各判一次，
 * 第二个必然漏，所以这里用的是假实现，只回答"收到的是什么"。
 */
class SessionAdminEndpointTest {

    private static final String SESSION = "claw4j:user:ethan:http:http:web-1";

    @Test
    @DisplayName("改名：204，标题去掉首尾空白后原样传给写入口")
    void renameTrimsAndPassesThrough() {
        RecordingAdmin admin = new RecordingAdmin(true);

        ResponseEntity<?> response = controller(admin).rename(SESSION, "ethan", new SessionController.RenameRequest("  十一月对账  "));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(admin.renames).containsExactly("ethan|" + SESSION + "|十一月对账");
    }

    @Test
    @DisplayName("改名：空白标题 400，一次都不往下传")
    void blankTitleIsRejected() {
        RecordingAdmin admin = new RecordingAdmin(true);

        assertThat(controller(admin).rename(SESSION, "ethan", new SessionController.RenameRequest("   ")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller(admin).rename(SESSION, "ethan", new SessionController.RenameRequest(null)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller(admin).rename(SESSION, "ethan", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(admin.renames).isEmpty();
    }

    @Test
    @DisplayName("改名：超过 80 字 400，正好 80 字放行")
    void titleLengthIsCheckedAtTheBoundary() {
        RecordingAdmin admin = new RecordingAdmin(true);
        SessionController controller = controller(admin);

        assertThat(controller.rename(SESSION, "ethan",
                new SessionController.RenameRequest("字".repeat(SessionAdmin.TITLE_MAX_LENGTH + 1))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.rename(SESSION, "ethan",
                new SessionController.RenameRequest("字".repeat(SessionAdmin.TITLE_MAX_LENGTH))).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("改名：不是这个人的会话回 404，与不存在同一个答案")
    void renameOfSomeoneElsesSessionIsNotFound() {
        ResponseEntity<?> response = controller(new RecordingAdmin(false))
                .rename(SESSION, "ethan", new SessionController.RenameRequest("十一月对账"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("删除：204；不是这个人的回 404")
    void removeReportsWhetherAnythingWasDeleted() {
        assertThat(controller(new RecordingAdmin(true)).remove(SESSION, "ethan").getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller(new RecordingAdmin(false)).remove(SESSION, "ethan").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("没装配写入口：两个端点都回 404，而不是端点消失或 500")
    void withoutAnAdminTheEndpointsStillAnswer() {
        SessionController controller = controller(null);

        assertThat(controller.rename(SESSION, "ethan", new SessionController.RenameRequest("x")).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.remove(SESSION, "ethan").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private static SessionController controller(SessionAdmin admin) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        if (admin != null) {
            beans.registerSingleton("sessionAdmin", admin);
        }
        HttpChannelProperties properties = new HttpChannelProperties();
        properties.setUsers(java.util.Set.of("ethan"));
        return new SessionController(beans.getBeanProvider(io.github.claw4j.domain.port.SessionQuery.class),
                beans.getBeanProvider(SessionAdmin.class),
                new HttpPrincipalResolver(properties));
    }

    /** 只记"收到什么"、只回答"改没改到"：归属判定在实现那一侧。 */
    private static final class RecordingAdmin implements SessionAdmin {

        private final boolean found;

        private final List<String> renames = new ArrayList<>();

        private RecordingAdmin(boolean found) {
            this.found = found;
        }

        @Override
        public boolean rename(String owner, String sessionId, String title) {
            renames.add(owner + "|" + sessionId + "|" + title);
            return found;
        }

        @Override
        public boolean remove(String owner, String sessionId) {
            return found;
        }
    }
}
