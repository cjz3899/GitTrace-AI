package com.junzhecai.gittrace.bootstrap;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(InfrastructureIT.MapperConfiguration.class)
class InfrastructureIT {

    @Autowired
    private SqlSessionFactory sqlSessionFactory;

    @Autowired
    private InfrastructureMapper mapper;

    @LocalServerPort
    private int port;

    @Test
    void migratesPostgresAndQueriesItThroughMybatisPlus() {
        assertThat(sqlSessionFactory.getConfiguration()).isInstanceOf(MybatisConfiguration.class);
        assertThat(mapper.schemaExists()).isTrue();
        assertThat(mapper.initialMigrationSucceeded()).isTrue();
    }

    @Test
    void callsSpringAiWithAnInProcessModel() {
        var content = "模型调用正常";
        ChatModel model = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage(content))));

        assertThat(ChatClient.create(model).prompt().user("验证模型适配").call().content())
                .isEqualTo(content);
    }

    @Test
    void servesHealthyHttpEndpoint() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5))
                .build();

        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"status\":\"UP\"");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @MapperScan(basePackageClasses = InfrastructureMapper.class, annotationClass = Mapper.class)
    static class MapperConfiguration {
    }
}

@Mapper
interface InfrastructureMapper {

    @Select("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'gittrace')")
    boolean schemaExists();

    @Select("SELECT EXISTS (SELECT 1 FROM public.flyway_schema_history WHERE version = '1' AND success)")
    boolean initialMigrationSucceeded();
}
