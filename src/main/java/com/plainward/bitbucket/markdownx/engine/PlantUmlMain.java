package com.plainward.bitbucket.markdownx.engine;

import java.util.Arrays;

/**
 * Starts PlantUML in its own process and ends that process after a time limit.
 *
 * Bitbucket kills a diagram that takes too long. This is for the case that Bitbucket
 * itself is gone and nobody is left to do it. (PlantUML's own -timeout option does not
 * work with -pipe.) The class runs outside Bitbucket and must not use anything else.
 */
public final class PlantUmlMain {

    private PlantUmlMain() {
    }

    /** @param args time limit in milliseconds, then the arguments for PlantUML */
    public static void main(String[] args) throws Exception {
        long limit = Long.parseLong(args[0]);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(limit);
            } catch (InterruptedException e) {
                // ends the process now
            }
            Runtime.getRuntime().halt(4);
        }, "time limit");
        watchdog.setDaemon(true);
        watchdog.setPriority(Thread.MAX_PRIORITY);
        watchdog.start();
        Class.forName("net.sourceforge.plantuml.Run").getMethod("main", String[].class)
                .invoke(null, (Object) Arrays.copyOfRange(args, 1, args.length));
    }
}
