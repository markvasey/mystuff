package org.example;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class MyByteInputStreamReader {
    final byte[] ByteBuffer = new byte[32768];

    public void ReadResponse(InputStream inputStream) {
        long eLapsedTimeReading;
        long eLapsedTimeSerialising;
        String responseData;
        try {
            final long starttime1 = System.currentTimeMillis();
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            for (int length; (length = inputStream.read(ByteBuffer)) != -1; ) {
                result.write(ByteBuffer, 0, length);
            }
            inputStream.close();
            final long endtime1 = System.currentTimeMillis();
            eLapsedTimeReading = endtime1 - starttime1;
            final long starttime2 = System.currentTimeMillis();
            responseData = result.toString(StandardCharsets.UTF_8);
            final long endtime2 = System.currentTimeMillis();
            eLapsedTimeSerialising = endtime2 - starttime2;
        } catch (IndexOutOfBoundsException | IOException e) {
            throw new RuntimeException("ByteInputStreamReaderBase.ReadResponse error: " + e);
        }
    }
}