/*
 * Copyright 2026 Cyface GmbH
 *
 * This file is part of the Serialization.
 *
 * The Serialization is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The Serialization is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with the Serialization. If not, see <http://www.gnu.org/licenses/>.
 */
package de.cyface.deserializer.factory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyArray;
import static org.hamcrest.Matchers.hasItemInArray;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import de.cyface.deserializer.UnsupportedFileVersion;
import de.cyface.deserializer.exceptions.InvalidLifecycleEvents;
import de.cyface.model.Event;
import de.cyface.model.Measurement;
import de.cyface.model.MeasurementIdentifier;
import de.cyface.model.MetaData;
import de.cyface.model.Modality;
import de.cyface.model.NoTracksRecorded;
import de.cyface.model.RawRecord;
import de.cyface.serializer.EventSerializer;
import de.cyface.serializer.LocationSerializer;

/**
 * Tests how {@link BinaryFormatDeserializer} finds the compression of its
 * input.
 */
class BinaryFormatDeserializerCompressionTest {

    private static final MeasurementIdentifier IDENTIFIER =
            new MeasurementIdentifier("test", 1);
    private static final long START = 1_700_000_000_000L;
    private static final int LOCATIONS = 5;

    /**
     * An uncompressed upload without version header and format version, as
     * partner apps send it, with 6 locations between a start and a stop
     * event. Raw DEFLATE decodes these bytes without an error to two bytes,
     * which parse as a message without any known field.
     */
    private static final byte[] UNCOMPRESSED_DEFLATE_DECODABLE = hex(""
            + "8a014c0a1080a0abfef962d00fd00fd00fd00fd00f120eb2bdd230f1"
            + "36ca4bba14d17782281a0e9ab4880df674d1219c12ca08b2162a0c8c"
            + "08e810930fc0118502df04320a56880a71b909940b8903aa01090880"
            + "d095ffbc311010aa010908f0fe95ffbc311011");

    /**
     * The encodings a sender may use for its data.
     */
    enum Encoding {
        GZIP(true, BinaryFormatDeserializerCompressionTest::gzip),
        ZLIB(true, bytes -> deflate(bytes, false)),
        RAW_DEFLATE(true, bytes -> deflate(bytes, true)),
        UNCOMPRESSED_WITH_HEADER(true, bytes -> bytes),
        UNCOMPRESSED_WITHOUT_HEADER(false, bytes -> bytes);

        private final boolean header;
        private final UnaryOperator<byte[]> compressor;

        Encoding(final boolean header,
                final UnaryOperator<byte[]> compressor) {
            this.header = header;
            this.compressor = compressor;
        }

        byte[] encode(final byte[] message) {
            return encode(message,
                    BinaryFormatDeserializer.TRANSFER_FILE_FORMAT_VERSION);
        }

        byte[] encode(final byte[] message, final short version) {
            return compressor.apply(
                    header ? withHeader(message, version) : message);
        }
    }

    @ParameterizedTest
    @EnumSource(Encoding.class)
    void testRead_forEncoding(final Encoding encoding) throws Exception {
        // Arrange
        final var data = encoding.encode(message(lifecycle(), locations()));

        // Act
        final var result = read(data);

        // Assert
        assertThat(result.getTracks(), hasSize(1));
        assertThat(result.getTracks().get(0).getLocationRecords(),
                hasSize(LOCATIONS));
    }

    /**
     * Raw DEFLATE decodes this uncompressed upload without an error, but to
     * a message without known fields. The deserializer must not stop there
     * with {@link NoTracksRecorded}.
     */
    @Test
    void testRead_forUncompressedDataThatDeflateDecodes() throws Exception {
        // Arrange
        final var inflated = inflate(UNCOMPRESSED_DEFLATE_DECODABLE, true);
        final var garbage = de.cyface.protos.model.Measurement
                .parseFrom(new ByteArrayInputStream(inflated));
        assertThat(garbage, is(de.cyface.protos.model.Measurement
                .getDefaultInstance()));

        // Act
        final var result = read(UNCOMPRESSED_DEFLATE_DECODABLE);

        // Assert
        assertThat(result.getTracks(), hasSize(1));
        assertThat(result.getTracks().get(0).getLocationRecords(),
                hasSize(6));
    }

    /**
     * The first two bytes of this raw DEFLATE stream pass the ZLIB header
     * check. Inflating it as ZLIB ends with an {@link EOFException}, which
     * must not stop the deserializer.
     */
    @Test
    void testRead_forRawDeflateWithZlibHeader() throws Exception {
        // Arrange
        final var data =
                rawDeflateWithZlibHeader(message(lifecycle(), locations()));
        assertThrows(EOFException.class, () -> inflate(data, false));

        // Act
        final var result = read(data);

        // Assert
        assertThat(result.getTracks(), hasSize(1));
        assertThat(result.getTracks().get(0).getLocationRecords(),
                hasSize(LOCATIONS));
    }

    /**
     * The attempt with the right compression finds the unsupported version.
     * The later attempts fail as well, but must not hide it.
     */
    @ParameterizedTest
    @EnumSource(value = Encoding.class,
            names = {"GZIP", "ZLIB", "RAW_DEFLATE"})
    void testRead_forUnsupportedVersion(final Encoding encoding) {
        // Arrange
        final var data = encoding.encode(message(lifecycle(), locations()),
                (short) 2);

        // Act
        final var exception = assertThrows(UnsupportedFileVersion.class,
                () -> read(data));

        // Assert
        assertThat(exception.getMessage(), containsString("(2)"));
        assertThat(exception.getSuppressed(), is(not(emptyArray())));
    }

    /**
     * Version 0 never existed, so such a header only occurs in data decoded
     * with the wrong compression. It must not be reported as an unsupported
     * version.
     */
    @ParameterizedTest
    @EnumSource(value = Encoding.class,
            names = {"RAW_DEFLATE", "UNCOMPRESSED_WITH_HEADER"})
    void testRead_forVersionZero(final Encoding encoding) {
        // Arrange
        final var data = encoding.encode(message(lifecycle(), locations()),
                (short) 0);

        // Act, Assert
        assertThrows(IOException.class, () -> read(data));
    }

    /**
     * Uncompressed uploads never use an older version, so such a header in
     * uncompressed data is invalid data.
     */
    @Test
    void testRead_forUncompressedDataWithUnsupportedVersion() {
        // Arrange
        final var data = Encoding.UNCOMPRESSED_WITH_HEADER
                .encode(message(lifecycle(), locations()), (short) 2);

        // Act
        final var exception =
                assertThrows(IOException.class, () -> read(data));

        // Assert
        assertThat(exception.getMessage(), is("Invalid version header."));
    }

    /**
     * A truncated raw DEFLATE stream that starts with a stored block. Read
     * as uncompressed data, its first bytes 0x00 and the low byte of the
     * block length look like a version header. The deserializer must report
     * the read error, not an unsupported version.
     */
    @Test
    void testRead_forTruncatedRawDeflateWithStoredBlock() {
        // Arrange
        final var payload = withHeader(message(lifecycle(), locations()),
                BinaryFormatDeserializer.TRANSFER_FILE_FORMAT_VERSION);
        final var data = truncatedStoredBlock(payload);
        assertThat(data[0], is((byte) 0x00));
        assertThat(data[1], is(not(anyOf(is((byte) 0), is((byte) 3)))));

        // Act, Assert
        assertThrows(IOException.class, () -> read(data));
    }

    /**
     * A raw DEFLATE stream whose decompressed data starts with version 2, but
     * whose decompression ends before all input is consumed. A wrong
     * decompression of other data behaves like this, so the version must
     * not be believed.
     */
    @Test
    void testRead_forVersionHeaderWithoutCompleteDecompression() {
        // Arrange
        final var payload = withHeader(message(lifecycle(), locations()),
                (short) 2);
        final var data = finalStoredBlockWithTrailingBytes(payload);

        // Act
        final var exception =
                assertThrows(IOException.class, () -> read(data));

        // Assert
        assertThat(exception.getSuppressed(),
                not(hasItemInArray(instanceOf(UnsupportedFileVersion.class))));
    }

    @Test
    void testRead_forIncompleteVersionHeader() {
        // Arrange
        final var data = new byte[] {0x00};

        // Act, Assert
        assertThrows(IOException.class, () -> read(data));
    }

    @Test
    void testRead_forInvalidLifecycleEvents() {
        // Arrange
        final var events = List.of(
                new Event(Event.EventType.LIFECYCLE_START, START, null),
                new Event(Event.EventType.LIFECYCLE_RESUME, START + 1, null),
                new Event(Event.EventType.LIFECYCLE_STOP,
                        START + LOCATIONS * 1000L, null));
        final var data = Encoding.RAW_DEFLATE
                .encode(message(events, locations()));

        // Act, Assert
        assertThrows(InvalidLifecycleEvents.class, () -> read(data));
    }

    @Test
    void testRead_forMeasurementWithoutLocations() {
        // Arrange
        final var data = Encoding.RAW_DEFLATE
                .encode(message(lifecycle(), List.of()));

        // Act, Assert
        assertThrows(NoTracksRecorded.class, () -> read(data));
    }

    @Test
    void testRead_forUndecodableData() {
        // Arrange
        final var data = "not a measurement"
                .getBytes(StandardCharsets.US_ASCII);

        // Act
        final var exception =
                assertThrows(IOException.class, () -> read(data));

        // Assert: one suppressed failure for each DEFLATE mode
        assertThat(exception.getSuppressed(), arrayWithSize(2));
    }

    private static Measurement read(final byte[] data) throws IOException,
            InvalidLifecycleEvents, UnsupportedFileVersion, NoTracksRecorded {
        final var metaData = MetaData.Companion.create(IDENTIFIER, "Pixel 3",
                "Android 12.0.0", "3.0.2", 500.5, UUID.randomUUID(),
                MetaData.CURRENT_VERSION, new Date());
        return new BinaryFormatDeserializer(metaData,
                new ByteArrayInputStream(data)).read();
    }

    private static List<Event> lifecycle() {
        return List.of(
                new Event(Event.EventType.LIFECYCLE_START, START, null),
                new Event(Event.EventType.LIFECYCLE_STOP,
                        START + LOCATIONS * 1000L, null));
    }

    private static List<RawRecord> locations() {
        final var locations = new ArrayList<RawRecord>(LOCATIONS);
        for (int i = 0; i < LOCATIONS; i++) {
            locations.add(new RawRecord(IDENTIFIER, START + i * 1000L,
                    51.05 + i * 0.0001, 13.73 + i * 0.0001, 10.0, 5.0,
                    Modality.BICYCLE));
        }
        return locations;
    }

    private static byte[] message(final List<Event> events,
            final List<RawRecord> locations) {
        return de.cyface.protos.model.Measurement.newBuilder()
                .setFormatVersion(
                        BinaryFormatDeserializer.TRANSFER_FILE_FORMAT_VERSION)
                .addAllEvents(EventSerializer.events(events))
                .setLocationRecords(LocationSerializer.locations(locations))
                .build().toByteArray();
    }

    private static byte[] hex(final String hex) {
        final var result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(
                    hex.substring(2 * i, 2 * i + 2), 16);
        }
        return result;
    }

    /**
     * Prepends the 2-byte version header of the Cyface format.
     */
    private static byte[] withHeader(final byte[] message,
            final short version) {
        final var result = new byte[message.length + 2];
        result[0] = (byte) (version >>> 8);
        result[1] = (byte) version;
        System.arraycopy(message, 0, result, 2, message.length);
        return result;
    }

    private static byte[] gzip(final byte[] data) {
        final var bytes = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(bytes)) {
            out.write(data);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    private static byte[] deflate(final byte[] data, final boolean nowrap) {
        final var deflater = new Deflater(5, nowrap);
        final var bytes = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(bytes, deflater)) {
            out.write(data);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        } finally {
            deflater.end();
        }
        return bytes.toByteArray();
    }

    private static byte[] inflate(final byte[] data, final boolean nowrap)
            throws IOException {
        final var inflater = new Inflater(nowrap);
        try (var in = new InflaterInputStream(
                new ByteArrayInputStream(data), inflater)) {
            return in.readAllBytes();
        } finally {
            inflater.end();
        }
    }

    /**
     * Stores <code>payload</code> in a final stored raw DEFLATE block and
     * appends bytes after the end of the DEFLATE stream.
     */
    private static byte[] finalStoredBlockWithTrailingBytes(
            final byte[] payload) {
        final int length = payload.length;
        final var stream = new ByteArrayOutputStream();
        stream.writeBytes(new byte[] {
                0x01, (byte) length, (byte) (length >>> 8),
                (byte) ~length, (byte) (~length >>> 8)});
        stream.writeBytes(payload);
        stream.writeBytes(new byte[] {0x01, 0x02, 0x03});
        return stream.toByteArray();
    }

    /**
     * Stores <code>payload</code> in a non-final stored raw DEFLATE block
     * and cuts the stream in the middle of the block.
     */
    private static byte[] truncatedStoredBlock(final byte[] payload) {
        final int length = payload.length;
        final var stream = new ByteArrayOutputStream();
        stream.writeBytes(new byte[] {
                0x00, (byte) length, (byte) (length >>> 8),
                (byte) ~length, (byte) (~length >>> 8)});
        stream.write(payload, 0, length / 2);
        return stream.toByteArray();
    }

    /**
     * Stores <code>message</code> uncompressed in two raw DEFLATE blocks,
     * such that the stream starts with a valid ZLIB header.
     * <p>
     * The first block holds the 9 bytes of an unknown Protobuf field 1
     * (fixed64), which the parser ignores. Its header byte 0x58 (not final,
     * stored, padding bits 01011) and the low byte of its length 0x09 form
     * the ZLIB header 0x5809. A ZLIB inflater reads the rest as a stored
     * block of 0xFFF6 bytes. It starts with a field of 65535 bytes taken
     * from the fixed64 value, so the inflater runs out of input.
     */
    private static byte[] rawDeflateWithZlibHeader(final byte[] message) {
        final var stream = new ByteArrayOutputStream();
        stream.writeBytes(new byte[] {
                0x58, 0x09, 0x00, (byte) 0xF6, (byte) 0xFF,
                0x09, 0x00, 0x12, (byte) 0xFF, (byte) 0xFF, 0x03, 0, 0, 0});
        final int length = message.length;
        stream.writeBytes(new byte[] {
                0x01, (byte) length, (byte) (length >>> 8),
                (byte) ~length, (byte) (~length >>> 8)});
        stream.writeBytes(message);
        return stream.toByteArray();
    }
}
