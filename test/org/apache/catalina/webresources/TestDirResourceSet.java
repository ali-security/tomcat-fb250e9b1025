/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.catalina.webresources;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

import org.apache.catalina.WebResource;
import org.apache.catalina.WebResourceLockSet.ResourceLock;
import org.apache.catalina.WebResourceRoot;
import org.apache.catalina.WebResourceSet;
import org.apache.catalina.startup.ExpandWar;
import org.apache.catalina.startup.TomcatBaseTest;

public class TestDirResourceSet extends AbstractTestResourceSet {

    private static Path tempDir;
    private static File dir1;

    @BeforeClass
    public static void before() throws IOException {
        tempDir = Files.createTempDirectory("test", new FileAttribute[0]);
        dir1 = new File(tempDir.toFile(), "dir1");
        TomcatBaseTest.recursiveCopy(new File("test/webresources/dir1").toPath(), dir1.toPath());
    }

    @AfterClass
    public static void after() {
        ExpandWar.delete(tempDir.toFile());
    }


    @Override
    public WebResourceRoot getWebResourceRoot() {
        TesterWebResourceRoot root = new TesterWebResourceRoot();
        WebResourceSet webResourceSet =
                new DirResourceSet(root, "/", getBaseDir().getAbsolutePath(), "/");
        webResourceSet.setReadOnly(false);
        root.setMainResources(webResourceSet);
        return root;
    }

    @Override
    protected boolean isWritable() {
        return true;
    }

    @Override
    public File getBaseDir() {
        return dir1;
    }

    @Override
    @Test
    public void testNoArgConstructor() {
        @SuppressWarnings("unused")
        Object obj = new DirResourceSet();
    }

    @Override
    protected String getNewDirName() {
        return "test-dir-01";
    }

    @Override
    protected String getNewFileNameNull() {
        return "test-null-01";
    }

    @Override
    protected String getNewFileName() {
        return "test-file-01";
    }


    /*
     * The same lock must be used for paths that only differ in case as the
     * underlying file system may be case insensitive.
     */
    @Test
    public void testLockCaseInsensitive() throws Exception {
        DirResourceSet dirResourceSet = createLockTestResourceSet();
        try {
            ResourceLock lockLower = dirResourceSet.lockForRead("/test.jsp");
            try {
                ResourceLock lockUpper = dirResourceSet.lockForRead("/TEST.JSP");
                try {
                    Assert.assertSame(lockLower, lockUpper);
                } finally {
                    dirResourceSet.unlockForRead(lockUpper);
                }
                ResourceLock lockMixed = dirResourceSet.lockForRead("/a/../Test.Jsp");
                try {
                    Assert.assertSame(lockLower, lockMixed);
                } finally {
                    dirResourceSet.unlockForRead(lockMixed);
                }
            } finally {
                dirResourceSet.unlockForRead(lockLower);
            }
        } finally {
            dirResourceSet.stop();
            dirResourceSet.destroy();
        }
    }


    /*
     * A read (e.g. HTTP GET) of a resource must not run concurrently with a
     * write (e.g. HTTP PUT) of the same resource using a different case.
     */
    @Test
    public void testGetResourceBlockedByWriteOfCaseVariant() throws Exception {
        final DirResourceSet dirResourceSet = createLockTestResourceSet();
        try {
            final AtomicReference<WebResource> result = new AtomicReference<>();
            Thread reader = new Thread() {
                @Override
                public void run() {
                    result.set(dirResourceSet.getResource("/test.jsp"));
                }
            };

            ResourceLock writeLock = dirResourceSet.lockForWrite("/TEST.JSP");
            try {
                reader.start();
                waitUntilQueued(writeLock, reader);
                Assert.assertTrue(writeLock.reentrantLock.hasQueuedThread(reader));
                Assert.assertNull(result.get());
            } finally {
                dirResourceSet.unlockForWrite(writeLock);
            }

            reader.join(10000);
            Assert.assertFalse(reader.isAlive());
            Assert.assertNotNull(result.get());
            Assert.assertTrue(result.get().isFile());
        } finally {
            dirResourceSet.stop();
            dirResourceSet.destroy();
        }
    }


    /*
     * A write (e.g. HTTP PUT) or delete (e.g. HTTP DELETE) of a resource must
     * not run concurrently with a read (e.g. HTTP GET) of the same resource
     * using a different case.
     */
    @Test
    public void testWriteAndDeleteBlockedByReadOfCaseVariant() throws Exception {
        final DirResourceSet dirResourceSet = createLockTestResourceSet();
        try {
            final AtomicBoolean writeResult = new AtomicBoolean(false);
            Thread writer = new Thread() {
                @Override
                public void run() {
                    writeResult.set(dirResourceSet.write("/new.jsp",
                            new ByteArrayInputStream("new".getBytes(StandardCharsets.ISO_8859_1)), true));
                }
            };

            ResourceLock readLock = dirResourceSet.lockForRead("/NEW.JSP");
            try {
                writer.start();
                waitUntilQueued(readLock, writer);
                Assert.assertTrue(readLock.reentrantLock.hasQueuedThread(writer));
                Assert.assertFalse(writeResult.get());
            } finally {
                dirResourceSet.unlockForRead(readLock);
            }

            writer.join(10000);
            Assert.assertFalse(writer.isAlive());
            Assert.assertTrue(writeResult.get());

            final WebResource resource = dirResourceSet.getResource("/new.jsp");
            Assert.assertTrue(resource.isFile());

            final AtomicBoolean deleteResult = new AtomicBoolean(false);
            Thread deleter = new Thread() {
                @Override
                public void run() {
                    deleteResult.set(resource.delete());
                }
            };

            readLock = dirResourceSet.lockForRead("/New.Jsp");
            try {
                deleter.start();
                waitUntilQueued(readLock, deleter);
                Assert.assertTrue(readLock.reentrantLock.hasQueuedThread(deleter));
                Assert.assertFalse(deleteResult.get());
            } finally {
                dirResourceSet.unlockForRead(readLock);
            }

            deleter.join(10000);
            Assert.assertFalse(deleter.isAlive());
            Assert.assertTrue(deleteResult.get());
            Assert.assertFalse(dirResourceSet.getResource("/new.jsp").exists());
        } finally {
            dirResourceSet.stop();
            dirResourceSet.destroy();
        }
    }


    private DirResourceSet createLockTestResourceSet() throws IOException {
        File lockTestDir = new File(tempDir.toFile(), "lock-test");
        if (!lockTestDir.isDirectory()) {
            Assert.assertTrue(lockTestDir.mkdirs());
        }
        File testJsp = new File(lockTestDir, "test.jsp");
        if (!testJsp.isFile()) {
            Files.write(testJsp.toPath(), "test".getBytes(StandardCharsets.ISO_8859_1));
        }
        DirResourceSet dirResourceSet =
                new DirResourceSet(new TesterWebResourceRoot(), "/", lockTestDir.getAbsolutePath(), "/");
        dirResourceSet.setReadOnly(false);
        return dirResourceSet;
    }


    private static void waitUntilQueued(ResourceLock resourceLock, Thread thread) throws InterruptedException {
        int count = 0;
        while (thread.isAlive() && !resourceLock.reentrantLock.hasQueuedThread(thread) && count < 200) {
            Thread.sleep(50);
            count++;
        }
    }
}
