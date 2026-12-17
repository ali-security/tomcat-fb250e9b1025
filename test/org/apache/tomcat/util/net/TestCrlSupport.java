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
package org.apache.tomcat.util.net;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

import org.apache.catalina.Context;
import org.apache.catalina.LifecycleState;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.tomcat.util.buf.ByteChunk;
import org.apache.tomcat.util.net.SSLHostConfigCertificate.StoreType;
import org.apache.tomcat.util.net.SSLHostConfigCertificate.Type;
import org.apache.tomcat.util.net.jsse.PEMFile;
import org.apache.tomcat.util.net.openssl.OpenSSLConf;
import org.apache.tomcat.util.net.openssl.OpenSSLConfCmd;

/**
 * Tests that a CRL configured on a connector is applied consistently by every TLS implementation, regardless of
 * whether the server certificate is provided via a key store or via PEM files.
 * <p>
 * The OpenSSL based implementation used to configure the CRL only when the server certificate and key were supplied
 * as PEM files, so with a key store the CRL was silently dropped and every revoked client certificate was accepted.
 */
@RunWith(Parameterized.class)
public class TestCrlSupport extends TomcatBaseTest {

    private static final String CRL_CA_CERT_PEM = TesterSupport.SSL_DIR + "crl-ca-cert.pem";
    private static final String CRL_CA_CRL_PEM = TesterSupport.SSL_DIR + "crl-ca-crl.pem";
    private static final String CRL_CA_CLIENT_VALID_PEM = TesterSupport.SSL_DIR + "user-crl-valid.pem";
    private static final String CRL_CA_CLIENT_REVOKED_PEM = TesterSupport.SSL_DIR + "user-crl-revoked.pem";

    private static final String JSSE_IMPLEMENTATION = "org.apache.tomcat.util.net.jsse.JSSEImplementation";
    private static final String OPENSSL_IMPLEMENTATION = "org.apache.tomcat.util.net.openssl.OpenSSLImplementation";

    @Parameters(name = "{0} with OpenSSL trust {2}, revoked cert {4}, CRL {5}")
    public static Collection<Object[]> parameters() {
        List<Object[]> parameterSets = new ArrayList<>();
        for (Boolean clientCertificateIsRevoked : booleans) {
            for (Boolean crlIsPopulated : booleans) {
                parameterSets.add(new Object[] { "JSSE", Boolean.FALSE, Boolean.FALSE,
                        JSSE_IMPLEMENTATION, clientCertificateIsRevoked, crlIsPopulated });
                parameterSets.add(new Object[] { "OpenSSL", Boolean.TRUE, Boolean.TRUE,
                        OPENSSL_IMPLEMENTATION, clientCertificateIsRevoked, crlIsPopulated });
                parameterSets.add(new Object[] { "OpenSSL", Boolean.TRUE, Boolean.FALSE,
                        OPENSSL_IMPLEMENTATION, clientCertificateIsRevoked, crlIsPopulated });
            }
        }

        return parameterSets;
    }

    @Parameter(0)
    public String connectorName;

    @Parameter(1)
    public boolean useOpenSSL;

    @Parameter(2)
    public boolean useOpenSSLTrust;

    @Parameter(3)
    public String sslImplementationName;

    @Parameter(4)
    public boolean clientCertificateIsRevoked;

    @Parameter(5)
    public boolean crlIsPopulated;


    @Override
    public void setUp() throws Exception {
        super.setUp();
        Tomcat tomcat = getTomcatInstance();
        TesterSupport.configureSSLImplementation(tomcat, sslImplementationName, useOpenSSL);
    }


    @Test
    public void testCrlClient() throws Exception {
        Tomcat tomcat = getTomcatInstance();
        TesterSupport.configureClientCertContext(tomcat, useOpenSSLTrust, TesterSupport.CLIENT_JKS,
                TesterSupport.CLIENT_CRL_JKS);
        if (tomcat.getConnector().getProtocolHandlerClassName().contains("Apr")) {
            configureApr(tomcat.getConnector().findSslHostConfigs()[0]);
        }
        // Configure the CRL
        if (crlIsPopulated) {
            tomcat.getConnector().findSslHostConfigs()[0].setCertificateRevocationListFile(
                    new File(TesterSupport.POPULATED_CRL).getAbsolutePath());
        } else {
            tomcat.getConnector().findSslHostConfigs()[0].setCertificateRevocationListFile(
                    new File(TesterSupport.EMPTY_CRL).getAbsolutePath());
        }

        if (clientCertificateIsRevoked) {
            TesterSupport.configureClientSsl(false, TesterSupport.CLIENT_CRL_JKS);
        } else {
            TesterSupport.configureClientSsl(false, TesterSupport.CLIENT_JKS);
        }

        tomcat.start();

        // Protected resource
        String body;
        try {
            ByteChunk res = getUrl("https://localhost:" + getPort() + "/protected");
            body = res.toString();
        } catch (IOException e) {
            // May be observed when client certificate is rejected
            body = "FAILED";
        }

        if (!clientCertificateIsRevoked || !crlIsPopulated) {
            Assert.assertEquals("OK-" + TesterSupport.ROLE, body);
        } else {
            Assert.assertFalse(body, body.startsWith("OK-"));
        }
    }


    /*
     * As testCrlClient() but self-contained: the client certificates and the CRL are issued by a dedicated test CA
     * (see keystore-info.txt) and the client certificate is required, and therefore verified, during the initial
     * handshake. When the CRL is not populated, no CRL is configured so the revoked certificate has to be accepted.
     *
     * With the server certificate from a key store, the OpenSSL based implementation used to skip the CRL
     * configuration entirely and accepted the revoked certificate.
     */
    @Test
    public void testCrlClientDedicatedCaServerKeyStore() throws Exception {
        doTestCrlClientDedicatedCa(StoreType.KEYSTORE);
    }


    /*
     * Control for testCrlClientDedicatedCaServerKeyStore() with the server certificate from PEM files.
     */
    @Test
    public void testCrlClientDedicatedCaServerPem() throws Exception {
        doTestCrlClientDedicatedCa(StoreType.PEM);
    }


    private void doTestCrlClientDedicatedCa(StoreType serverCertificateStoreType) throws Exception {
        configureDedicatedCaContext(serverCertificateStoreType);
        if (clientCertificateIsRevoked) {
            configureDedicatedCaClient(CRL_CA_CLIENT_REVOKED_PEM);
        } else {
            configureDedicatedCaClient(CRL_CA_CLIENT_VALID_PEM);
        }

        Tomcat tomcat = getTomcatInstance();
        tomcat.start();
        Assert.assertEquals(LifecycleState.STARTED, tomcat.getConnector().getState());
        if (useOpenSSL) {
            // Ensure the OpenSSL context was successfully initialised
            Assert.assertNotEquals(0, tomcat.getConnector().findSslHostConfigs()[0].getOpenSslContext().longValue());
        }

        ByteChunk res = null;
        try {
            res = getUrl("https://localhost:" + getPort() + "/");
        } catch (IOException e) {
            // Expected when the TLS handshake failed as the client certificate has been revoked.
        }

        if (!clientCertificateIsRevoked || !crlIsPopulated) {
            Assert.assertNotNull("Client certificate was rejected", res);
            Assert.assertEquals("OK", res.toString());
        } else {
            Assert.assertNull("Revoked client certificate was accepted", res);
        }
    }


    /*
     * TesterSupport.initSsl() configures APR/native with the server key in PEM files and OpenSSL trust. Hold the
     * server key in a Java key store and use the requested trust, as for the other connectors. Also require the
     * client certificate in the initial handshake: APR/native does not support the renegotiation used to request
     * the client certificate for CLIENT-CERT authentication (see TesterSupport.isRenegotiationSupported()).
     */
    private void configureApr(SSLHostConfig sslHostConfig) throws Exception {
        SSLHostConfigCertificate certificate = sslHostConfig.getCertificates().iterator().next();
        certificate.setCertificateFile(null);
        certificate.setCertificateKeyFile(null);
        certificate.setCertificateKeystore(loadKeyStore(TesterSupport.LOCALHOST_RSA_JKS));
        if (!useOpenSSLTrust) {
            sslHostConfig.setCaCertificateFile(null);
            sslHostConfig.setTrustStore(loadKeyStore(TesterSupport.CA_JKS));
        }
        sslHostConfig.setCertificateVerification("required");
    }


    private void configureDedicatedCaContext(StoreType serverCertificateStoreType) throws Exception {
        Tomcat tomcat = getTomcatInstance();

        Connector connector = tomcat.getConnector();
        connector.setSecure(true);
        Assert.assertTrue(connector.setProperty("SSLEnabled", "true"));

        SSLHostConfig sslHostConfig = new SSLHostConfig();
        SSLHostConfigCertificate certificate = new SSLHostConfigCertificate(sslHostConfig, Type.UNDEFINED);
        sslHostConfig.addCertificate(certificate);
        connector.addSslHostConfig(sslHostConfig);

        sslHostConfig.setSslProtocol("tls");
        // Use TLSv1.2 so a rejected client certificate always fails the handshake
        sslHostConfig.setProtocols(Constants.SSL_PROTO_TLSv1_2);
        sslHostConfig.setCertificateVerification("required");

        // Server certificate (issued by the standard test CA)
        if (serverCertificateStoreType == StoreType.KEYSTORE) {
            certificate.setCertificateKeystoreFile(new File(TesterSupport.LOCALHOST_RSA_JKS).getAbsolutePath());
        } else {
            certificate.setCertificateFile(new File(TesterSupport.LOCALHOST_RSA_CERT_PEM).getAbsolutePath());
            certificate.setCertificateKeyFile(new File(TesterSupport.LOCALHOST_RSA_KEY_PEM).getAbsolutePath());
        }

        // Client certificate trust (the dedicated CRL test CA)
        if (useOpenSSLTrust) {
            sslHostConfig.setCaCertificateFile(new File(CRL_CA_CERT_PEM).getAbsolutePath());
            // The test certificates do not specify an OCSP responder so disable OCSP. Revocation is checked via the CRL.
            OpenSSLConf openSslConf = new OpenSSLConf();
            OpenSSLConfCmd noOcspCheck = new OpenSSLConfCmd();
            noOcspCheck.setName("NO_OCSP_CHECK");
            noOcspCheck.setValue("true");
            openSslConf.addCmd(noOcspCheck);
            sslHostConfig.setOpenSslConf(openSslConf);
        } else {
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            trustStore.setCertificateEntry("ca", loadPem(CRL_CA_CERT_PEM).getCertificates().get(0));
            sslHostConfig.setTrustStore(trustStore);
        }

        // The CRL revokes the user-crl-revoked certificate
        if (crlIsPopulated) {
            sslHostConfig.setCertificateRevocationListFile(new File(CRL_CA_CRL_PEM).getAbsolutePath());
        }

        // No file system docBase required
        Context ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "simple", new TesterSupport.SimpleServlet());
        ctx.addServletMappingDecoded("/", "simple");
    }


    private static void configureDedicatedCaClient(String clientPem) throws Exception {
        PEMFile pemFile = loadPem(clientPem);
        KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        keyStore.load(null, null);
        keyStore.setKeyEntry("client", pemFile.getPrivateKey(), TesterSupport.JKS_PASS.toCharArray(),
                pemFile.getCertificates().toArray(new Certificate[0]));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, TesterSupport.JKS_PASS.toCharArray());

        SSLContext sc = SSLContext.getInstance(Constants.SSL_PROTO_TLSv1_2);
        sc.init(kmf.getKeyManagers(), TesterSupport.getTrustManagers(), null);
        HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
    }


    private static PEMFile loadPem(String path) throws Exception {
        return new PEMFile(new File(path).getAbsolutePath());
    }


    private static KeyStore loadKeyStore(String path) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("JKS");
        try (InputStream is = new FileInputStream(path)) {
            keyStore.load(is, TesterSupport.JKS_PASS.toCharArray());
        }
        return keyStore;
    }
}
