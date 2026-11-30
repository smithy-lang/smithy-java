/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.serde.event;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class EventPipeStreamTest {
    public static final String[] SOURCES = {
            """
                    O thou my lovely boy, who in thy pow'r
                    Dost hold time's fickle glass, his fickle hour,
                    Who hast by waning grown, and therein show'st,
                    Thy lover's with'ring, as thy sweet self grow'st,
                    If nature (sov'reign mistress over wrack)
                    As thou go'st onwards still will pluck thee back,
                    She keeps thee to this purpose, that her skill
                    May time disgrace, and wretched minute kill.
                    Yet fear her, O thou minion of her pleasure,
                    She may detain but not still keep her treasure!
                    Her audit (though delay'd) answer'd must be,
                    And her quietus is to render thee.
                    """,
            """
                    Es hielo abrasador, es fuego helado,
                    es herida que duele y no se siente,
                    es un soñado bien, un mal presente,
                    es un breve descanso muy cansado.
                    Es un descuido que nos da cuidado,
                    un cobarde, con nombre de valiente,
                    un andar solitario entre la gente,
                    un amar solamente ser amado.
                    Es una libertad encarcelada,
                    que dura hasta el postrero parasismo,
                    enfermedad que crece si es curada.
                    Este es el niño Amor, este es su abismo.
                    ¡Mirad cuál amistad tendrá con nada
                    el que en todo es contrario de sí mismo!
                    """,
            """
                    太乙近天都，
                    连山到海隅。
                    白云回望合，
                    青霭入看无。
                    分野中峰变，
                    阴晴众壑殊。
                    欲投人处宿，
                    隔水问樵夫。
                    """,
            """
                    من آن ملّای رومی‌ام که از نظمم شکر خیزد
                    """
    };

    @ParameterizedTest
    @MethodSource("sources")
    void testEventInputStream(String source) throws IOException {
        var eventInputStream = new EventPipeStream();
        Thread.ofVirtual().start(() -> {
            for (var idx = 0; idx < source.length(); idx++) {
                eventInputStream.write(ByteBuffer.wrap(charToUtf8Bytes(source.charAt(idx))));
            }
            eventInputStream.complete();
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        eventInputStream.transferTo(out);
        assertEquals(source, out.toString());
    }

    static String[] sources() {
        return SOURCES;
    }

    static byte[] charToUtf8Bytes(char c) {
        return Character.toString(c).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void writeMessagesToFlushesOncePerEvent() throws IOException {
        var pipe = new EventPipeStream();
        var events = new String[] {"syn", "event-two", "fin"};
        Thread.ofVirtual().start(() -> {
            for (var e : events) {
                pipe.write(ByteBuffer.wrap(e.getBytes(StandardCharsets.UTF_8)));
            }
            pipe.complete();
        });

        // Records the bytes accumulated at each flush() so we can assert one flush == one whole event.
        var flushes = new ArrayList<String>();
        var current = new ByteArrayOutputStream();
        var recordingSink = new OutputStream() {
            @Override
            public void write(int b) {
                current.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                current.write(b, off, len);
            }

            @Override
            public void flush() {
                flushes.add(current.toString(StandardCharsets.UTF_8));
                current.reset();
            }
        };

        pipe.writeMessagesTo(recordingSink);

        // One flush per event, in order, proving boundaries are preserved (transferTo would coalesce them).
        assertEquals(List.of("syn", "event-two", "fin"), flushes);
    }

    @Test
    @Timeout(10)
    void closingAFullPipeDoesNotWaitAndReleasesAWaitingProducer() throws Exception {
        var pipe = new EventPipeStream();
        var blocked = new CountDownLatch(1);
        var producer = Thread.startVirtualThread(() -> {
            try {
                // More than the pipe holds: the producer ends up waiting for room.
                for (int i = 0; i < 100; i++) {
                    if (i == 16) {
                        blocked.countDown();
                    }
                    pipe.write(ByteBuffer.wrap(new byte[] {1}));
                }
            } catch (IllegalStateException expected) {
                // The pipe was closed under it.
            }
        });
        blocked.await();
        Thread.sleep(100);

        // The consumer gives up without having read anything. Nobody else will make room.
        pipe.close();

        producer.join(5_000);
        Assertions.assertFalse(producer.isAlive(), "the producer is still waiting");
        Assertions.assertThrows(IllegalStateException.class,
                () -> pipe.write(ByteBuffer.wrap(new byte[] {1})));
    }
}
