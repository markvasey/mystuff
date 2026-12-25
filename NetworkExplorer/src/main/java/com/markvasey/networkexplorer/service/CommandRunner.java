package com.markvasey.networkexplorer.service;

import java.time.Duration;
import java.util.List;

public interface CommandRunner {

    record CommandResult(int exitCode, String stdout, String stderr, boolean timedOut) {
        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    CommandResult run(List<String> command, Duration timeout);
}
