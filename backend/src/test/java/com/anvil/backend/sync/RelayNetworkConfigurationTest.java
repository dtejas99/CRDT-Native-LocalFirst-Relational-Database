package com.anvil.backend.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.AnvilApplication;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

class RelayNetworkConfigurationTest {
    @Test
    void bindsToConfiguredNonDefaultLoopbackAddress() throws Exception {
        String previousAddress = System.getProperty("ANVIL_SERVER_ADDRESS");
        String previousPort = System.getProperty("server.port");
        System.setProperty("ANVIL_SERVER_ADDRESS", "127.0.0.2");
        System.setProperty("server.port", "0");
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(AnvilApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties("spring.datasource.url=jdbc:h2:mem:relay_bind_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                        "server.address=${ANVIL_SERVER_ADDRESS:127.0.0.1}",
                        "logging.level.root=ERROR", "spring.main.banner-mode=off")
                .run("--spring.datasource.url=jdbc:h2:mem:relay_bind_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                        "--spring.datasource.driver-class-name=org.h2.Driver",
                        "--spring.datasource.username=sa", "--spring.datasource.password=")) {
            assertEquals("127.0.0.2", context.getEnvironment().getProperty("server.address"));
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.2", port), 2_000);
                assertTrue(socket.isConnected());
            }
        } finally {
            restore("ANVIL_SERVER_ADDRESS", previousAddress);
            restore("server.port", previousPort);
        }
    }

    @Test
    void environmentVariablesBindToSpringBootTlsSettings() {
        String previousEnabled = System.getProperty("ANVIL_SERVER_SSL_ENABLED");
        String previousKeyStore = System.getProperty("ANVIL_SERVER_SSL_KEY_STORE");
        String previousPassword = System.getProperty("ANVIL_SERVER_SSL_KEY_STORE_PASSWORD");
        String previousType = System.getProperty("ANVIL_SERVER_SSL_KEY_STORE_TYPE");
        System.setProperty("ANVIL_SERVER_SSL_ENABLED", "true");
        System.setProperty("ANVIL_SERVER_SSL_KEY_STORE", "file:C:/anvil-test/relay.p12");
        System.setProperty("ANVIL_SERVER_SSL_KEY_STORE_PASSWORD", "test-only-keystore-secret");
        System.setProperty("ANVIL_SERVER_SSL_KEY_STORE_TYPE", "PKCS12");
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(AnvilApplication.class)
                .web(WebApplicationType.NONE)
                .properties("spring.datasource.url=jdbc:h2:mem:relay_tls_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                        "server.ssl.enabled=${ANVIL_SERVER_SSL_ENABLED:false}",
                        "server.ssl.key-store=${ANVIL_SERVER_SSL_KEY_STORE:}",
                        "server.ssl.key-store-password=${ANVIL_SERVER_SSL_KEY_STORE_PASSWORD:}",
                        "server.ssl.key-store-type=${ANVIL_SERVER_SSL_KEY_STORE_TYPE:PKCS12}",
                        "logging.level.root=ERROR", "spring.main.banner-mode=off")
                .run("--spring.datasource.url=jdbc:h2:mem:relay_tls_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                        "--spring.datasource.driver-class-name=org.h2.Driver",
                        "--spring.datasource.username=sa", "--spring.datasource.password=")) {
            ServerProperties properties = Binder.get(context.getEnvironment())
                    .bind("server", Bindable.of(ServerProperties.class)).orElseThrow(IllegalStateException::new);
            assertTrue(properties.getSsl().isEnabled());
            assertEquals("file:C:/anvil-test/relay.p12", properties.getSsl().getKeyStore());
            assertEquals("test-only-keystore-secret", properties.getSsl().getKeyStorePassword());
            assertEquals("PKCS12", properties.getSsl().getKeyStoreType());
        } finally {
            restore("ANVIL_SERVER_SSL_ENABLED", previousEnabled);
            restore("ANVIL_SERVER_SSL_KEY_STORE", previousKeyStore);
            restore("ANVIL_SERVER_SSL_KEY_STORE_PASSWORD", previousPassword);
            restore("ANVIL_SERVER_SSL_KEY_STORE_TYPE", previousType);
        }
    }

    @Test
    void productionPropertiesKeepLoopbackDefaultAndTlsEnvironmentMappings() throws Exception {
        String properties = Files.readString(Path.of("src/main/resources/application.properties"));
        assertTrue(properties.contains("server.address=${ANVIL_SERVER_ADDRESS:127.0.0.1}"));
        assertTrue(properties.contains("server.ssl.enabled=${ANVIL_SERVER_SSL_ENABLED:false}"));
        assertTrue(properties.contains("server.ssl.key-store=${ANVIL_SERVER_SSL_KEY_STORE:}"));
        assertTrue(properties.contains("server.ssl.key-store-password=${ANVIL_SERVER_SSL_KEY_STORE_PASSWORD:}"));
        assertTrue(properties.contains("server.ssl.key-store-type=${ANVIL_SERVER_SSL_KEY_STORE_TYPE:PKCS12}"));
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}
