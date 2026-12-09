package com.example.mockagent.http;

import feign.Client;
import net.bytebuddy.description.type.TypeDescription;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import static org.assertj.core.api.Assertions.assertThat;

/** The matchers must cover every implementation, not one hard-coded concrete class. */
class HttpInterceptInstallerTest {

    @Test
    void feignMatcherCoversDefaultAndCustomClientsButNotTheInterface() throws Exception {
        assertThat(matches(HttpInterceptInstaller.feignClientMatcher(),
                Client.Default.class)).isTrue();
        assertThat(matches(HttpInterceptInstaller.feignClientMatcher(),
                CustomClient.class)).isTrue();
        assertThat(matches(HttpInterceptInstaller.feignClientMatcher(),
                Client.class)).isFalse();
        assertThat(matches(HttpInterceptInstaller.feignClientMatcher(),
                AbstractClient.class)).isFalse();
    }

    @Test
    void restTemplateMatcherCoversConcreteFactoriesButNotTheInterceptingWrapper() throws Exception {
        assertThat(matches(HttpInterceptInstaller.restTemplateFactoryMatcher(),
                SimpleClientHttpRequestFactory.class)).isTrue();
        Class<?> intercepting = Class.forName(
                "org.springframework.http.client.InterceptingClientHttpRequestFactory");
        assertThat(matches(HttpInterceptInstaller.restTemplateFactoryMatcher(),
                intercepting)).isFalse();
        assertThat(matches(HttpInterceptInstaller.restTemplateFactoryMatcher(),
                String.class)).isFalse();
    }

    private boolean matches(net.bytebuddy.matcher.ElementMatcher<TypeDescription> matcher,
                            Class<?> type) {
        return matcher.matches(TypeDescription.ForLoadedType.of(type));
    }

    private static final class CustomClient implements Client {
        @Override
        public feign.Response execute(feign.Request request, feign.Request.Options options) {
            throw new UnsupportedOperationException();
        }
    }

    private abstract static class AbstractClient implements Client {
    }
}
