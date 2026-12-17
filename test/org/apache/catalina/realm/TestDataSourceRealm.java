/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.catalina.realm;

import java.lang.reflect.Proxy;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.util.List;

import javax.security.auth.x500.X500Principal;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.LifecycleException;
import org.apache.juli.logging.LogFactory;
import org.easymock.EasyMock;
import org.ietf.jgss.GSSName;

/*
 * Upstream runs these tests against an embedded Derby database. Derby is not
 * part of this build so TesterRealmDatabase is used instead.
 */
public class TestDataSourceRealm {

    protected static class TesterDataSourceRealm extends DataSourceRealm {
        protected final TesterRealmDatabase database;
        protected volatile boolean available = true;
        public TesterDataSourceRealm(TesterRealmDatabase database) {
            this.database = database;
        }
        @Override
        protected Connection open() {
            // Replace DataSource use and JNDI access with the tester database
            // Simulate a DataSource that cannot provide a connection
            if (!available) {
                return null;
            }
            return database.getConnection();
        }
        @Override
        protected void initInternal() throws LifecycleException {
            // Avoid heavy lifecycle and JMX, however container log is needed
            containerLog = LogFactory.getLog(TestDataSourceRealm.class);
            // Needed for CLIENT-CERT authentication
            x509UsernameRetriever = new X509SubjectDnRetriever();
        }
    }

    private TesterDataSourceRealm db;

    private static TesterRealmDatabase createDatabase(boolean roles) {
        TesterRealmDatabase database = new TesterRealmDatabase();
        database.addUser("tomcat", "password");
        database.addUser("random", "password");
        database.addUser("CN=tomcat", "password");
        if (roles) {
            database.addUserRole("tomcat", "admin");
            database.addUserRole("tomcat", "foo");
        }
        return database;
    }

    private static TesterDataSourceRealm createRealm(TesterRealmDatabase database, boolean roleStore) {
        TesterDataSourceRealm realm = new TesterDataSourceRealm(database);
        realm.setUserTable("users");
        realm.setUserNameCol("user_name");
        realm.setUserCredCol("user_pass");
        if (roleStore) {
            realm.setUserRoleTable("user_roles");
            realm.setRoleNameCol("role_name");
        }
        return realm;
    }

    @Test
    public void testRealm() throws Exception {

        db = createRealm(createDatabase(true), true);

        db.start();

        Principal p = db.authenticate("tomcat", "bar");
        Assert.assertNull(p);

        p = db.authenticate("blabla", "bar");
        Assert.assertNull(p);

        p = db.authenticate("tomcat", "password");
        Assert.assertTrue(p instanceof GenericPrincipal);
        GenericPrincipal gp = (GenericPrincipal) p;
        Assert.assertTrue(gp.hasRole("foo"));
        Assert.assertTrue(gp.hasRole("admin"));
        Assert.assertFalse(gp.hasRole("manager"));

        p = db.getPrincipal("tomcat");
        Assert.assertTrue(p instanceof GenericPrincipal);
        gp = (GenericPrincipal) p;
        Assert.assertTrue(gp.hasRole("foo"));
        Assert.assertTrue(gp.hasRole("admin"));
        Assert.assertFalse(gp.hasRole("manager"));

        String pass = db.getPassword("tomcat");
        Assert.assertEquals("password", pass);

        List<String> roles = db.getRoles("tomcat");
        Assert.assertEquals(2, roles.size());

        // A user that does not exist in the database must not be found
        p = db.getPrincipal("blabla");
        Assert.assertNull(p);

        p = db.getPrincipal("random");
        Assert.assertTrue(p instanceof GenericPrincipal);
        gp = (GenericPrincipal) p;
        Assert.assertEquals(0, gp.getRoles().length);

        db.stop();
    }

    @Test
    public void testRealmWithoutRoleStore() throws Exception {

        db = createRealm(createDatabase(false), false);

        db.start();

        // Default strict mode with no role store. Authentication of a valid
        // user must succeed with an empty role list rather than fail.
        Principal p = db.authenticate("tomcat", "bar");
        Assert.assertNull(p);

        p = db.authenticate("tomcat", "password");
        Assert.assertTrue(p instanceof GenericPrincipal);
        GenericPrincipal gp = (GenericPrincipal) p;
        Assert.assertEquals(0, gp.getRoles().length);

        p = db.getPrincipal("tomcat");
        Assert.assertTrue(p instanceof GenericPrincipal);
        gp = (GenericPrincipal) p;
        Assert.assertEquals(0, gp.getRoles().length);

        p = db.getPrincipal("blabla");
        Assert.assertNull(p);

        List<String> roles = db.getRoles("tomcat");
        Assert.assertNotNull(roles);
        Assert.assertEquals(0, roles.size());

        db.stop();
    }

    @Test
    public void testAuthOnlyWithoutRoleStore() throws Exception {

        db = createRealm(createDatabase(false), false);
        db.setAllRolesMode("authOnly");

        db.start();

        Assert.assertNull(db.authenticate("tomcat", "bar"));

        Principal p = db.authenticate("tomcat", "password");
        Assert.assertTrue(p instanceof GenericPrincipal);
        Assert.assertEquals(0, ((GenericPrincipal) p).getRoles().length);

        p = db.getPrincipal("tomcat");
        Assert.assertTrue(p instanceof GenericPrincipal);
        Assert.assertEquals(0, ((GenericPrincipal) p).getRoles().length);

        Assert.assertNull(db.getPrincipal("blabla"));

        db.stop();
    }

    @Test
    public void testUnknownUserNotAuthenticated() throws Exception {

        db = createRealm(createDatabase(true), true);

        db.start();

        // Authentication mechanisms where the credentials are validated
        // outside of the Realm (CLIENT-CERT, SPNEGO, ...) only ask the Realm
        // for the Principal. A user that does not exist must not be
        // authenticated.
        Assert.assertNull(db.authenticate("blabla"));
        Assert.assertNull(db.authenticate(createCertificateChain("CN=blabla")));
        Assert.assertNull(db.authenticate(createGssName("blabla@EXAMPLE.COM"), null));

        // Users that do exist are still found
        Principal p = db.authenticate("tomcat");
        Assert.assertTrue(p instanceof GenericPrincipal);
        Assert.assertTrue(((GenericPrincipal) p).hasRole("admin"));

        p = db.authenticate(createCertificateChain("CN=tomcat"));
        Assert.assertTrue(p instanceof GenericPrincipal);
        Assert.assertEquals("CN=tomcat", p.getName());

        p = db.authenticate(createGssName("tomcat@EXAMPLE.COM"), null);
        Assert.assertTrue(p instanceof GenericPrincipal);
        Assert.assertEquals("tomcat", p.getName());
        Assert.assertTrue(((GenericPrincipal) p).hasRole("foo"));

        db.stop();
    }

    @Test
    public void testRoleLookupFailure() throws Exception {

        TesterRealmDatabase database = createDatabase(true);
        db = createRealm(database, true);

        db.start();

        Assert.assertNotNull(db.authenticate("tomcat", "password"));
        Assert.assertNotNull(db.getPrincipal("tomcat"));

        database.setFailRoleQueries(true);

        // A failed role lookup must fail authentication rather than return a
        // Principal without roles
        Assert.assertNull(db.getRoles("tomcat"));
        Assert.assertNull(db.authenticate("tomcat", "password"));
        Assert.assertNull(db.getPrincipal("tomcat"));
        Assert.assertNull(db.authenticate("tomcat"));
        Assert.assertNull(db.authenticate(createGssName("tomcat@EXAMPLE.COM"), null));

        database.setFailRoleQueries(false);

        Assert.assertNotNull(db.authenticate("tomcat", "password"));
        Assert.assertNotNull(db.getPrincipal("tomcat"));

        db.stop();
    }

    @Test
    public void testDatabaseUnavailable() throws Exception {

        db = createRealm(createDatabase(true), true);

        db.start();

        db.available = false;

        // No Principal may be returned if the database cannot be reached
        Assert.assertNull(db.authenticate("tomcat", "password"));
        Assert.assertNull(db.getPrincipal("tomcat"));
        Assert.assertNull(db.authenticate("tomcat"));
        Assert.assertNull(db.authenticate(createCertificateChain("CN=tomcat")));
        Assert.assertNull(db.authenticate(createGssName("tomcat@EXAMPLE.COM"), null));

        db.available = true;

        Assert.assertNotNull(db.authenticate("tomcat", "password"));
        Assert.assertNotNull(db.getPrincipal("tomcat"));

        db.stop();
    }


    static X509Certificate[] createCertificateChain(String subject) {
        X509Certificate cert = EasyMock.createNiceMock(X509Certificate.class);
        EasyMock.expect(cert.getSubjectX500Principal()).andStubReturn(new X500Principal(subject));
        EasyMock.replay(cert);
        return new X509Certificate[] { cert };
    }


    static GSSName createGssName(final String name) {
        return (GSSName) Proxy.newProxyInstance(TestDataSourceRealm.class.getClassLoader(),
                new Class<?>[] { GSSName.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "toString":
                            return name;
                        case "hashCode":
                            return Integer.valueOf(System.identityHashCode(proxy));
                        case "equals":
                            return Boolean.valueOf(proxy == args[0]);
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
