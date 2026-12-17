/*
 * Copyright 2020-2026 Cyface GmbH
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import de.cyface.deserializer.Deserializer;
import de.cyface.deserializer.UnsupportedFileVersion;
import de.cyface.deserializer.exceptions.InvalidLifecycleEvents;
import de.cyface.model.Measurement;
import de.cyface.model.MeasurementIdentifier;
import de.cyface.model.MetaData;
import de.cyface.model.NoTracksRecorded;

/**
 * A {@link Deserializer} for a file in Cyface binary format. Constructs a new measurement from a ZLIB compressed
 * <code>InputStream</code> of data.
 * <p>
 * A {@link DeserializerFactory} is necessary to create such a <code>Deserializer</code>.
 * 
 * @see DeserializerFactory
 */
public class BinaryFormatDeserializer implements Deserializer {
    /**
     * Used to serialize objects of this class. Only change this if this classes attribute set has changed.
     */
    private static final long serialVersionUID = -706300845329533657L;
    /**
     * The default value for the parameter "nowrap" used in the Cyface Binary Format. This parameter needs to be passed
     * to the Inflater's constructor to decompress the compressed bytes.
     */
    private static final boolean NOWRAP = true;
    /**
     * The current version of the transferred file. This is always specified by the first two bytes of the file
     * transferred and helps compatible APIs to process data from different client versions.
     */
    public static final short TRANSFER_FILE_FORMAT_VERSION = 3;

    /**
     * The meta information about the {@link Measurement}. This information is not part of the datafiles but is usually
     * stored alongside the binary data. It is usually used to get a glimpse into what data to expect.
     */
    private final MetaData metaData;
    /**
     * The stream of compressed data to load locations and measured data points from
     */
    private final InputStream compressedData;

    /**
     * Creates a new completely initialized object of this class. The constructor is not public, since one should use a
     * {@link DeserializerFactory} to create instances of this class.
     * 
     * @param metaData The meta information about the {@link Measurement}. This information is not part of the datafiles
     *            but is usually stored alongside the binary data. It is usually used to get a glimpse into what data to
     *            expect
     * @param compressedData The stream of compressed data to load locations and measured data points from
     */
    BinaryFormatDeserializer(final MetaData metaData, final InputStream compressedData) {
        this.metaData = Objects.requireNonNull(metaData);
        this.compressedData = Objects.requireNonNull(compressedData);
    }

    /**
     * Reads the measurement in two steps. The first step finds the
     * compression: it tries GZIP (only with the GZIP magic bytes), DEFLATE
     * with ZLIB header and raw DEFLATE (first the mode the header check
     * suggests) and finally uncompressed data. An attempt fails on any
     * <code>IOException</code>, on {@link UnsupportedFileVersion} and if the
     * decoded message contains no known field, because decoding with the
     * wrong mode can produce such a message without an error. The second
     * step builds the tracks from the first message that was decoded.
     *
     * @return The deserialized measurement
     * @throws IOException If no attempt succeeds. Contains the failures of
     *             the other attempts as suppressed exceptions.
     * @throws UnsupportedFileVersion If no attempt succeeds and one of them
     *             found an unsupported format version. Contains the
     *             failures of the other attempts as suppressed exceptions.
     * @throws InvalidLifecycleEvents If the decoded lifecycle events are
     *             invalid
     * @throws NoTracksRecorded If the decoded message contains no track
     */
    @Override
    public Measurement read() throws IOException, InvalidLifecycleEvents,
            UnsupportedFileVersion, NoTracksRecorded {
        final var message = decode(compressedData.readAllBytes());
        return V3UncompressedBinaryFormatDeserializer.toMeasurement(
                metaData, message);
    }

    /**
     * Decodes <code>bytes</code> with the first compression that yields a
     * plausible Protobuf message, see {@link #read()}.
     */
    private static de.cyface.protos.model.Measurement decode(
            final byte[] bytes) throws IOException, UnsupportedFileVersion {
        final var failures = new ArrayList<Exception>();
        if (isGzip(bytes)) {
            try {
                return readGzip(bytes);
            } catch (final IOException | UnsupportedFileVersion e) {
                failures.add(e);
            }
        }
        // `isZlib` may be a false positive, so both modes are tried.
        final boolean isZlibWrapped = isZlib(bytes);
        for (final boolean zlibWrapped
                : new boolean[] {isZlibWrapped, !isZlibWrapped}) {
            try {
                return readDeflate(bytes, zlibWrapped);
            } catch (final IOException | UnsupportedFileVersion e) {
                failures.add(e);
            }
        }
        // Some partner apps upload uncompressed Protobuf.
        try {
            return parse(new ByteArrayInputStream(bytes), null);
        } catch (final IOException | UnsupportedFileVersion e) {
            failures.add(e);
        }
        throw failure(failures);
    }

    /**
     * Selects the failure to report if no attempt succeeds: an
     * {@link UnsupportedFileVersion}, because only an attempt that
     * decompressed all data reports one, or else the failure of the last
     * attempt. The other failures are added to it as suppressed exceptions.
     *
     * @return An {@link IOException} to throw
     * @throws UnsupportedFileVersion If one attempt found an unsupported
     *             format version
     */
    private static IOException failure(final List<Exception> failures)
            throws UnsupportedFileVersion {
        final var reported = failures.stream()
                .filter(UnsupportedFileVersion.class::isInstance)
                .findFirst()
                .orElse(failures.get(failures.size() - 1));
        failures.stream()
                .filter(failure -> failure != reported)
                .forEach(reported::addSuppressed);
        if (reported instanceof UnsupportedFileVersion) {
            throw (UnsupportedFileVersion) reported;
        }
        return (IOException) reported;
    }

    /** Returns true if the bytes start with the GZIP magic number 0x1F 0x8B. */
    private static boolean isGzip(final byte[] bytes) {
        return bytes.length >= 2
                && (bytes[0] & 0xFF) == 0x1F
                && (bytes[1] & 0xFF) == 0x8B;
    }

    /**
     * Returns true if the bytes start with a valid ZLIB header.
     * A ZLIB stream satisfies: (CMF & 0x0F) == 8 AND (CMF * 256 + FLG) % 31 == 0.
     */
    private static boolean isZlib(final byte[] bytes) {
        return bytes.length >= 2
                && (bytes[0] & 0x0F) == 8
                && ((bytes[0] & 0xFF) * 256 + (bytes[1] & 0xFF)) % 31 == 0;
    }

    /**
     * Decompresses <code>compressedBytes</code> as GZIP and parses the result.
     */
    private static de.cyface.protos.model.Measurement readGzip(
            final byte[] compressedBytes)
            throws IOException, UnsupportedFileVersion {
        try (final var gzipStream = new GZIPInputStream(
                new ByteArrayInputStream(compressedBytes))) {
            // Reading to the end checks the CRC of the GZIP trailer
            return parse(gzipStream, () -> true);
        }
    }

    /**
     * Decompresses <code>compressedBytes</code> using an {@link Inflater} and
     * parses the result.
     *
     * @param isZlibWrapped <code>true</code> to use standard ZLIB
     *            (nowrap=false), <code>false</code> to use raw DEFLATE
     *            (nowrap=true)
     */
    private static de.cyface.protos.model.Measurement readDeflate(
            final byte[] compressedBytes, final boolean isZlibWrapped)
            throws IOException, UnsupportedFileVersion {
        final var inflater = new Inflater(!isZlibWrapped);
        final var source = new ByteArrayInputStream(compressedBytes);
        try (final var inflated = new InflaterInputStream(source, inflater)) {
            return parse(inflated, () -> inflater.finished()
                    && inflater.getRemaining() == 0
                    && source.available() == 0);
        } finally {
            // InflaterInputStream does not end an Inflater it did not create.
            inflater.end();
        }
    }

    /**
     * Parses a decompressed stream as a Protobuf message, handling both the
     * Cyface format (which prepends a 2-byte version header) and the
     * external format (raw protobuf, no header).
     * <p>
     * The Cyface version header always starts with 0x00 (high byte of a
     * big-endian short for any version &lt; 256). Protobuf field tags can
     * never start with 0x00 (field number 0 is illegal), so the two formats
     * are unambiguous.
     *
     * @param decompressedStream The data to parse
     * @param decodedCompletely Tells, after the stream was read to its end,
     *            whether a decompression consumed all input, or
     *            <code>null</code> for uncompressed data. A version header
     *            other than the current one is an
     *            {@link UnsupportedFileVersion} only after a complete
     *            decompression: a wrong decompression fails or ends early.
     *            In uncompressed data any other version, also a newer one,
     *            is invalid data, because uncompressed uploads always use the
     *            current version.
     * @throws IOException If the stream is not a Protobuf message, the
     *             message contains no known field or the version header is
     *             invalid: incomplete, 0 (which never existed) or another
     *             version without a complete decompression
     * @throws UnsupportedFileVersion If completely decompressed data has an
     *             unsupported version header
     */
    private static de.cyface.protos.model.Measurement parse(
            final InputStream decompressedStream,
            final BooleanSupplier decodedCompletely)
            throws IOException, UnsupportedFileVersion {
        final var pushback = new PushbackInputStream(decompressedStream, 2);
        final var firstTwoBytes = new byte[2];
        final int bytesRead = pushback.readNBytes(firstTwoBytes, 0, 2);
        if (bytesRead >= 1 && firstTwoBytes[0] == 0x00) {
            // Cyface format: validate the consumed 2-byte header
            if (bytesRead < 2 || firstTwoBytes[1] == 0x00) {
                throw new IOException("Invalid version header.");
            }
            final int version = firstTwoBytes[1] & 0xFF;
            if (version != TRANSFER_FILE_FORMAT_VERSION) {
                if (decodedCompletely == null) {
                    throw new IOException("Invalid version header.");
                }
                pushback.transferTo(OutputStream.nullOutputStream());
                if (!decodedCompletely.getAsBoolean()) {
                    throw new IOException("Invalid version header.");
                }
                throw new UnsupportedFileVersion(String.format(
                        "Encountered data in invalid format version (%s).",
                        version));
            }
        } else if (bytesRead > 0) {
            pushback.unread(firstTwoBytes, 0, bytesRead);
        }
        // Stream now points at the raw protobuf payload.
        final var message =
                de.cyface.protos.model.Measurement.parseFrom(pushback);
        if (!hasKnownField(message)) {
            throw new IOException(
                    "Decoded data contains no known Measurement field.");
        }
        return message;
    }

    /**
     * Returns true if at least one field of the message is set. A message
     * that only contains unknown fields is the result of decoding with the
     * wrong compression mode.
     */
    private static boolean hasKnownField(
            final de.cyface.protos.model.Measurement message) {
        return message.getFormatVersion() != 0
                || message.hasLocationRecords()
                || message.hasAccelerationsBinary()
                || message.hasRotationsBinary()
                || message.hasDirectionsBinary()
                || message.getEventsCount() > 0
                || message.getImagesCount() > 0
                || message.getVideosCount() > 0
                || message.hasCapturingLog();
    }

    @Override
    public List<MeasurementIdentifier> peakIntoDatabase() {
        return Collections.singletonList(metaData.getIdentifier());
    }
}
