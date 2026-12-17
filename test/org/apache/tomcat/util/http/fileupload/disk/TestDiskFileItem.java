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
package org.apache.tomcat.util.http.fileupload.disk;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Temporary files used to store uploaded data must be removed once the
 * associated {@link DiskFileItem} is no longer used, even if the application
 * did not (or could not) explicitly delete them.
 */
public class TestDiskFileItem {

    private File repository;


    @Before
    public void setUp() {
        repository = new File(System.getProperty("java.io.tmpdir"), "TestDiskFileItem");
        Assert.assertTrue(repository.isDirectory() || repository.mkdirs());
    }


    @After
    public void tearDown() {
        File[] files = repository.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        repository.delete();
    }


    @Test
    public void testFinalizeDeletesTempFile() throws Exception {
        DiskFileItem item = createItem();

        Assert.assertFalse(item.isInMemory());
        File tempFile = item.getStoreLocation();
        Assert.assertNotNull(tempFile);
        Assert.assertTrue(tempFile.exists());

        item.finalize();

        Assert.assertFalse(tempFile.exists());
    }


    @Test
    public void testFinalizeInMemory() throws Exception {
        DiskFileItem item = new DiskFileItem("field", "application/octet-stream", false,
                "file.txt", 1024, repository);
        try (OutputStream os = item.getOutputStream()) {
            os.write("data".getBytes(StandardCharsets.ISO_8859_1));
        }
        Assert.assertTrue(item.isInMemory());

        // Nothing to clean up - must not fail
        item.finalize();

        Assert.assertEquals("data", item.getString());
    }


    @Test
    public void testFinalizeNoData() {
        DiskFileItem item = new DiskFileItem("field", "application/octet-stream", false,
                "file.txt", 0, repository);

        // No output stream was ever created - must not fail
        item.finalize();
    }


    /*
     * The uploaded file is never explicitly deleted (e.g. the deletion failed
     * because the application left a stream open). The temporary file must
     * still be removed once the item is garbage collected else the disk could
     * eventually fill.
     */
    @Test
    public void testTempFileDeletedOnGarbageCollection() throws Exception {
        File tempFile = createItemAndGetStoreLocation();
        Assert.assertTrue(tempFile.exists());

        int count = 0;
        while (tempFile.exists() && count < 100) {
            System.gc();
            System.runFinalization();
            Thread.sleep(100);
            count++;
        }

        Assert.assertFalse(tempFile.exists());
    }


    private File createItemAndGetStoreLocation() throws IOException {
        // The item is not referenced once this method returns
        DiskFileItem item = createItem();
        return item.getStoreLocation();
    }


    private DiskFileItem createItem() throws IOException {
        // Threshold of zero so the data is always written to disk
        DiskFileItem item = new DiskFileItem("field", "application/octet-stream", false,
                "file.txt", 0, repository);
        try (OutputStream os = item.getOutputStream()) {
            os.write("data".getBytes(StandardCharsets.ISO_8859_1));
        }
        return item;
    }
}
