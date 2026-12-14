CREATE ROLE local_demo_reader LOGIN PASSWORD 'demo_only';
CREATE TABLE facts(id text PRIMARY KEY, tenant_id text NOT NULL, status text NOT NULL,
    zone text NOT NULL, code text NOT NULL, private_note text NOT NULL, MEASURE numeric NOT NULL);
CREATE TABLE labels(tenant_id text NOT NULL, zone text NOT NULL, code text NOT NULL,
    label text NOT NULL, PRIMARY KEY(zone,code));
INSERT INTO facts VALUES
    ('a','TENANT','FIRST','east','x','hidden',10),
    ('b','TENANT','FIRST','west','x','hidden',20),
    ('c','TENANT','SECOND','east','y','hidden',60),
    ('d','TENANT','SECOND','west','z','hidden',30),
    ('e','other','FIRST','west','x','hidden',900);
INSERT INTO labels VALUES ('TENANT','east','x','red'),('TENANT','west','x','blue'),('other','east','y','hidden');
GRANT SELECT ON facts,labels TO local_demo_reader;
