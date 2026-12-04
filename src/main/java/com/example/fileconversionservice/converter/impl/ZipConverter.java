package com.example.fileconversionservice.converter.impl;

import com.example.fileconversionservice.converter.Converter;
import com.example.fileconversionservice.converter.ConverterRegistry;
import com.example.fileconversionservice.converter.FileType;
import com.example.fileconversionservice.exception.ConversionException;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Component
@Slf4j
public class ZipConverter implements Converter {

    // максимальный суммарный размер распакованных данных (100МБ)
    private static final long MAX_TOTAL_UNCOMPRESSED_SIZE = 100L * 1024 * 1024;

    // Максимальная глубина вложенности (ZIP внутри ZIP)
    private static final int MAX_RECURSION_DEPTH = 5;

    // Максимальное количество файлов в архиве
    private static final int MAX_FILES = 1000;

    private final ConverterRegistry registry;

    public ZipConverter(@Lazy ConverterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean supports(FileType type) {
        return type == FileType.ZIP;
    }

    // Публичная точка входа - вызываем convertInternal() с глубиной 0
    @Override
    public byte[] convert(byte[] source, String fileName) {
        AtomicLong totalUncompressedSize = new AtomicLong(0);
        AtomicInteger filesCount = new AtomicInteger(0);
        return convertInternal(source, fileName, 0, totalUncompressedSize, filesCount);
    }

    private byte[] convertInternal(byte[] source,
                                   String fileName,
                                   int depth,
                                   AtomicLong totalUncompressedSize,
                                   AtomicInteger filesCount) {

        if (depth > MAX_RECURSION_DEPTH) {
            throw new ConversionException("ZIP recursion depth exceeded ("
                    + MAX_RECURSION_DEPTH + "): " + fileName);
        }

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(source))) {
            PDFMergerUtility merger = new PDFMergerUtility();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            merger.setDestinationStream(out);

            // Список для хранения всех буферов, чтобы закрыть их в finally
            List<RandomAccessReadBuffer> buffers = new ArrayList<>();

            try {
                ZipEntry entry;
                boolean hasFiles = false;

                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }

                    // Сквозная проверка количства файлов
                    int currentFiles = filesCount.incrementAndGet();
                    if (currentFiles > MAX_FILES) {
                        throw new ConversionException("ZIP contains too many files (>"
                                + MAX_FILES + "): " + fileName);
                    }

                    hasFiles = true;

                    byte[] entryBytes = zis.readAllBytes();

                    long currentTotal = totalUncompressedSize.addAndGet(entryBytes.length);
                    if (currentTotal > MAX_TOTAL_UNCOMPRESSED_SIZE) {
                        throw new ConversionException("ZIP uncompressed size exceeded (>"
                                + MAX_TOTAL_UNCOMPRESSED_SIZE + " bytes): " + fileName);
                    }

                    byte[] pdf;
                    FileType entryType = FileType.fromFileName(entry.getName());
                    if (entryType == FileType.ZIP) {
                        // Вложенный ZIP — напрямую, чтобы сохранить сквозные счётчики
                        pdf = convertInternal(entryBytes, entry.getName(), depth + 1, totalUncompressedSize, filesCount);
                    } else {
                        // не ZIP - через Registry (TxtConverter/ImageConverter)
                        pdf = registry.convert(entryBytes, entry.getName());
                    }

                    RandomAccessReadBuffer buffer = new RandomAccessReadBuffer(pdf);
                    buffers.add(buffer);
                    merger.addSource(buffer);
                }

                if (!hasFiles) {
                    throw new ConversionException("ZIP archive is empty: " + fileName);
                }

                merger.mergeDocuments(IOUtils.createMemoryOnlyStreamCache());
                return out.toByteArray();

            } finally {
                // Закрываем все буферы, даже если mergeDocuments() упал
                for (RandomAccessReadBuffer buffer : buffers) {
                    try {
                        buffer.close();
                    } catch (IOException e) {
                        // логируем, но не прерываем закрытие остальных
                        log.warn("Failed to close RandomAccessReadBuffer", e);
                    }
                }
            }
        } catch (IOException e) {
            throw new ConversionException("ZIP to PDF failed: " + fileName, e);
        }
    }
}
