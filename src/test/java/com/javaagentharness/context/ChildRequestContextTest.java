package com.javaagentharness.context;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChildRequestContextTest {

    @Test
    void cancelPropagatesFromParent() {
        CancellableRequestContext parent = new CancellableRequestContext();
        ChildRequestContext child = parent.spawnChild();
        ChildRequestContext grand = child.spawnChild();

        assertThat(child.spawnDepth()).isEqualTo(1);
        assertThat(grand.spawnDepth()).isEqualTo(2);
        assertThat(grand.isCancelled()).isFalse();

        parent.cancel();
        assertThat(child.isCancelled()).isTrue();
        assertThat(grand.isCancelled()).isTrue();
    }

    @Test
    void localCancelDoesNotAffectSibling() {
        CancellableRequestContext parent = new CancellableRequestContext();
        ChildRequestContext a = parent.spawnChild();
        ChildRequestContext b = parent.spawnChild();

        a.cancel();
        assertThat(a.isCancelled()).isTrue();
        assertThat(b.isCancelled()).isFalse();
        assertThat(parent.isCancelled()).isFalse();
    }

    @Test
    void childCancelPropagatesToDescendants() {
        ChildRequestContext mid = BackgroundRequestContext.INSTANCE.spawnChild();
        ChildRequestContext leaf = mid.spawnChild();
        mid.cancel();
        assertThat(leaf.isCancelled()).isTrue();
    }
}
