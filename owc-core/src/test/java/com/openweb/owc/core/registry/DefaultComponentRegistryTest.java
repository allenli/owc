package com.openweb.owc.core.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DefaultComponentRegistryTest {

    interface ServiceA {
    }

    interface ServiceB {
    }

    @Test
    void registerAndResolve() {
        ComponentRegistry registry = new DefaultComponentRegistry();
        ServiceA instance = new ServiceA() {
        };
        registry.register(ServiceA.class, instance);
        assertThat(registry.resolve(ServiceA.class)).isSameAs(instance);
        assertThat(registry.contains(ServiceA.class)).isTrue();
        assertThat(registry.contains(ServiceB.class)).isFalse();
    }

    @Test
    void duplicateRegistrationIsRejected() {
        ComponentRegistry registry = new DefaultComponentRegistry();
        registry.register(ServiceA.class, new ServiceA() {
        });
        assertThatThrownBy(() -> registry.register(ServiceA.class, new ServiceA() {
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already registered");
    }

    @Test
    void unresolvedTypeIsRejected() {
        ComponentRegistry registry = new DefaultComponentRegistry();
        assertThatThrownBy(() -> registry.resolve(ServiceB.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No component registered");
    }
}
