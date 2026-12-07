/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

class LimitedBodyInputStreamTest {
    @Test
    void exactLimitAllowsEofAfterMixedReads() throws Exception {
        var body = new LimitedBodyInputStream(new ByteArrayInputStream(new byte[]{1, 2, 3}), 3);
        assertThat(body.read()).isEqualTo(1);
        assertThat(body.skip(1)).isEqualTo(1);
        assertThat(body.readAllBytes()).containsExactly((byte) 3);
        assertThat(body.read()).isEqualTo(-1);
    }

    @Test
    void overflowConsumesOnlyOneExtraByte() throws Exception {
        var source = new ByteArrayInputStream(new byte[]{1, 2, 0, 4});
        var body = new LimitedBodyInputStream(source, 2);
        assertThat(body.readNBytes(2)).containsExactly((byte) 1, (byte) 2);
        assertThat(body.read(new byte[0])).isZero();
        assertThatThrownBy(body::read).isInstanceOf(LimitedBodyInputStream.BodyLimitExceededException.class);
        assertThatThrownBy(body::read).isInstanceOf(LimitedBodyInputStream.BodyLimitExceededException.class);
        assertThat(source.available()).isEqualTo(1);
    }

    @Test
    void zeroLimitDistinguishesEmptyAndNonEmptyBodies() throws Exception {
        var empty = new LimitedBodyInputStream(new ByteArrayInputStream(new byte[0]), 0);
        assertThat(empty.read()).isEqualTo(-1);
        var nonEmpty = new LimitedBodyInputStream(new ByteArrayInputStream(new byte[]{0}), 0);
        assertThatThrownBy(nonEmpty::read).isInstanceOf(LimitedBodyInputStream.BodyLimitExceededException.class);
    }
}
