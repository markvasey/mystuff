package org.example;

import lombok.Getter;
import java.io.IOException;
import java.io.InputStream;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class MyJava21HttpClient {
    @Getter
    long ElapsedTime = 0;
    @Getter
    long ElapsedTimeWaiting = 0;
    @Getter
    long ElapsedTimeReadingData = 0;
    @Getter
    long ElapsedTimeFilteringData = 0;
    @Getter
    long ElapsedTimeSendingData = 0;

    private final HttpClient MyHttpClient;

    public void ResetElapsedTime() {
        ElapsedTime = 0;
        ElapsedTimeWaiting = 0;
        ElapsedTimeReadingData = 0;
        ElapsedTimeFilteringData = 0;
        ElapsedTimeSendingData = 0;
    }

    public MyJava21HttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder();
        MyHttpClient = builder.build();
    }

    public void PostRawUnsecureResponseOrErrorCode(String httpURL, String formData, String cookie, boolean filterFordTable) {
        long startTime = System.currentTimeMillis();
        try {
            final long startTime1 = System.currentTimeMillis();
            URI uri = new URI(httpURL);
            //Note: this posts the login form with login credentials which will get a new JsessionId in the response headers cookie
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(uri)
                    .header("Cookie", cookie)
                    .header("Referer", "referer")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formData))
                    .build();
            final long endTime1 = System.currentTimeMillis();
            final long startTime2 = System.currentTimeMillis();
            HttpResponse<InputStream> httpResponse = MyHttpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            ElapsedTimeSendingData += System.currentTimeMillis() - startTime2;
            final long startTime3 = System.currentTimeMillis();
            int responseCode = httpResponse.statusCode();
            String response = "";
            if (responseCode == HttpURLConnection.HTTP_OK) {
                try (InputStream is = httpResponse.body()) {
                    ElapsedTimeWaiting += System.currentTimeMillis() - startTime3 + endTime1 - startTime1;
                    MyByteInputStreamReader bis = new MyByteInputStreamReader();
                    bis.ReadResponse(is);
                    //response =
                    //ElapsedTimeReadingData = ...
                    //ElapsedTimeFilteringData += ...
                }
            }
        } catch (URISyntaxException | InterruptedException | IOException ex) {
            throw new RuntimeException(ex);
        }
    }
}
