[![Coverage Status](https://coveralls.io/repos/github/CBIIT/crdc-ctdc-backend/badge.svg)](https://coveralls.io/github/CBIIT/crdc-ctdc-backend)
[![Codacy Badge](https://app.codacy.com/project/badge/Grade/197ca1f70b6a47618332548b6da480c1)](https://www.codacy.com/gh/CBIIT/bento-backend?utm_source=github.com&amp;utm_medium=referral&amp;utm_content=CBIIT/bento-backend&amp;utm_campaign=Badge_Grade)
# Clinical and Translational Data Commons backend 
Clinical and Translational Data Commons backend is based on the  Bento Backend Framework.

## CTDC program index

The `programs` index in [es_indices_ctdc.yml](src/main/resources/yaml/es_indices_ctdc.yml)
contains one document per program, including programs without studies. It stores
the six program metadata fields and a nested `studies` array containing
`study_id`, `study_accession`, `study_short_name`, and `study_name`.
Only studies linked to the program by `belongs_to` are included.
The integer `study_count` is the size of that deduplicated list and is zero for
programs without studies. Select `study_count` on `ProgramNode` to retrieve it.

The private GraphQL `getAllPrograms` query uses this index. For a details lookup,
pass `program_short_name: ["YOUR_PROGRAM_SHORT_NAME"]` and select the metadata
and `studies` fields on `ProgramNode`. The return type is `[ProgramNode]`, not a
single object. No match returns an empty list; a program with no studies has
`studies: []`. Metadata fields are nullable, including `program_full_description`.
The short-name filter is an exact keyword match. Results default to sorting by
`program_sort_order` ascending, with missing sort orders indexed as `100000`.
Pass `order_by: "program_short_name"` to sort alphabetically instead.

The index also includes a program-less `ProgramNode` containing all studies with
no `belongs_to` relationship to a program. Its metadata fields are null and its
`is_program` value is `"is not program"`; every other program has `"is program"`.
This field exists only at the program level, not on nested `ProgramStudy` entries.
Filter `getAllPrograms(is_program: ["is not program"])` to retrieve this Initiatives
detail data, or use `["is program"]` to exclude it from a program list.
Affiliation filtering is scoped to `getAllPrograms`, not the standalone study queries.

Run the index loader with the CTDC configuration to create/populate `programs`
before querying it; restarting the API does not load the index. The legacy
`es_indices_bento.yml` definition is for the Bento configuration, not the CTDC
loader. After renaming `study_has_program` to `is_program`, reload the `programs`
index and update clients to use the new field and filter argument and the new
values `"is program"` and `"is not program"`.

## CTDC therapy table

`tab_therapies` holds one document per participant and distinct therapy dose
(participant, course number, therapy name, category, dose, units, frequency and
responses). `therapy_data_file` holds one document per therapy dose and each
participant, specimen, or study ZIP file available through it. Participant-level
study, program, diagnosis, demographic, specimen, and surgery values are arrays.
`therapy_row_id` uniquely identifies a `tab_therapies` row: it is the MD5 of
that grouping key, so it stays stable across re-indexing, and
`therapy_data_file` documents carry the ID of the row they belong to.

- `therapyOverview` pages `tab_therapies` (default sort `participant_id`, ties
  broken by `therapy_row_id` so pages never repeat or skip rows).
- `therapy_data_files` pages `therapy_data_file` (default sort `data_file_name`).
- `participant_data_files` accepts `therapy_record_id` to filter file rows by
  their participant's matching therapy records.
- With therapy filters active, the CTDC backend first matches them together on
  `tab_therapies` and then scopes participant, biospecimen, and file tables and
  their counts to those participants. Send the same therapy filters to each
  table and count field's parent query; aliases can still have different filters.
- `searchParticipants.numberOfTherapyByDose` uses a CTDC GraphQL resolver to
  count matching `tab_therapies` documents before pagination. It uses the
  filters shared with `therapyOverview`, so `association` does not affect it.
- `searchParticipants.numberOfTherapies` is the number of matching
  `tab_therapies` documents (therapy-dose rows), not distinct therapy names.
- `therapyCountByTherapy`, `therapyCountByTherapyCategory`,
  `therapyCountByTherapyType`, `therapyCountByBestResponseToTherapy`,
  `therapyCountByCurrentResponseToTherapy`, `therapyCountByTherapyDoseUnits`,
  `therapyCountByTherapyFrequency`, and their `filter*` pairs count therapy-dose
  rows in `tab_therapies` instead of participants. `therapy_dose_units` and
  `therapy_frequency` filters are accepted by `searchParticipants`,
  `participantOverview`, and the two therapy table queries. Participant overview
  matches these values across a participant's therapies, not necessarily on the
  same therapy record.

For display, `therapyOverview` returns `ctep_disease_term` as a string or null.
Its `study_short_name`, `program_name`, and `program_short_name` remain lists.
`therapy_data_files` returns `study_short_name`, `program_name`, `program_short_name`,
and `ctep_disease_term` as strings or null. If multiple
distinct indexed values occur, a scalar field returns the first sorted value and
logs an error. Indexed arrays and list-valued filter arguments remain unchanged, so
this response conversion does not require reindexing. Restart the backend after
updating the schema.

Load `tab_therapies`, `therapy_data_file`, and `tab_data_files` (and reload
`programs`) with the CTDC index loader before using these queries. Reload
`tab_data_files` after changing its projection to add `therapy_record_id`, and
reload `tab_participants` to enable the participant therapy dose filters and
alphabetically ordered `therapy_name` lists. The participant's pipe-separated
`therapy_string` retains the submitted names.

GraphQL operation fixtures are stored in
[src/test/resources/graphql/operations](src/test/resources/graphql/operations)
and loaded from the test classpath.

## CTDC program count

`searchParticipants.numberOfPrograms` counts distinct program short names for
matching participants, excluding programs whose name is missing or `Not Applicable`.
Other search counts and program facets are unchanged. Reload the
`widgets_facets_counts` index from Neo4j after this change; until then the new
count field is not populated.

## CTDC anatomical-site filtering

`searchParticipants(anatomical_collection_site: ["Abdominal Wall"])` uses an
exact keyword filter. The `therapy_count` and `biospecimen_data_file` projections
title-case anatomical collection sites to match the participant facets, including
nested `biospecimen_info` values in `therapy_count`. Reload both indices from Neo4j using
[es_indices_ctdc.yml](src/main/resources/yaml/es_indices_ctdc.yml) after this
change; restarting the API does not update existing documents.

Therapy names and combinations preserve their original case and trim surrounding
whitespace across participant, biospecimen, and file filters. Therapy categories,
types, and response filters likewise preserve case and trim whitespace.
Reload `tab_biospecimens`, `biospecimen_data_file`, `study_file_overview`, and
`therapy_count` from Neo4j to apply these normalization corrections. The
`biospecimen_data_file` projection also title-cases anatomical collection sites
to match facet selections.

## CTDC Race facet

The CTDC index projections normalize race to an array of individual categories.
Both pipe-delimited strings (for example, `White|Asian`) and existing lists are
accepted. Values are flattened, split on `|`, trimmed, deduplicated, and stripped
of null/empty entries. No participant rows are expanded by this normalization.
OpenSearch keyword terms aggregations count each document once per applicable
race, so race counts may sum to more than the participant total. Race multiselect
continues to use OR within the race selection and AND with other facet filters.
The self-excluding Race facet continues to ignore only its own selection.

The private OpenSearch GraphQL schema exposes race output fields as `[String]`,
including single-race records. Clients consuming those fields must handle lists;
race filter arguments remain `[String]`.

Rebuild/reload the following indices using
[es_indices_ctdc.yml](src/main/resources/yaml/es_indices_ctdc.yml) before using
the updated facets and filters: `widgets_facets_counts`, `tab_participants`,
`tab_biospecimens`, `tab_data_files`, `cart_data_files`, `biospecimen_data_file`,
`study_file_overview`, `therapy_count`, and `clinical_data_tab`.
Restarting the API or reindexing old OpenSearch documents without rerunning the
Neo4j projections does not normalize previously indexed values.

## CTDC Therapy facet

Therapy names are normalized the same way as race. Every index projection splits
`therapy.therapy_name` on `|` and `,`, trims, deduplicates, and drops empty entries, so the
indexed `therapy_name` keyword field holds individual therapies (for example,
`Lenalidomide|Dexamethasone` indexes `Lenalidomide` and `Dexamethasone`). The
`participantCountByTherapy`, `therapyCountByTherapy`, `numberOfTherapies` and home
page therapy counts therefore count each therapy once, and filtering by one therapy
matches records that list it in a combination. `therapy_string` keeps the submitted
name; `therapyOverview` and `therapy_data_files` return it as `therapy_name`. Rows
are not expanded, so therapy counts may sum to more than the row total.
All commas are treated as delimiters, including commas that may be part of a name.

Reload `home_page`, `widgets_facets_counts`, `tab_therapies`, `therapy_data_file`,
`tab_participants`, `tab_biospecimens`, `tab_data_files`, `cart_data_files`,
`biospecimen_data_file`, and `study_file_overview` from Neo4j to apply this.

Run the configuration/query regressions with
`mvn -Dtest=RaceFacetConfigurationTest test`. To also verify mixed scalar/list
fixtures, actual bucket counts, totals, and multiselect against **disposable**
Neo4j (APOC enabled, authentication disabled) and OpenSearch instances, run:

```sh
mvn -Dtest=RaceFacetConfigurationTest,RaceFacetIntegrationTest \
  -Drace.test.neo4j.uri=bolt://localhost:7687 \
  -Drace.test.opensearch.url=http://localhost:9200 test
```

The integration test creates and removes fixture nodes labeled `RaceFacetTest`
and a uniquely named test index. Without both endpoint properties, it is skipped.
Do not point it at production or shared application databases.

# Bento Backend Framework Configuration Guide
This is the user documentation for the Bento Backend.

## Introduction
The Bento Backend Framework is a server-side backend written in Java to be used with Bento based applications. The Bento Backend is meant to be used in conjunction with the Bento Frontend Framework and a Neo4j database running the GraphQL plugin.

The Bento Backend can be found in this Github Repository: [Bento Backend](https://github.com/CBIIT/bento-backend)
## Pre-requisites
*   Java 11 or newer installed on the server hosting the Bento Backend
*   The Neo4j database containing the Bento data has been initialized and is running

## Configuration
The following file will need to be edited to configure the Bento Backend Code to work within a Bento based application:

**````src/main/resources/application.properties````**

1.  create this file by creating a copy of ````src/main/resources/application_example.properties```` and renaming it to use as a starting point.
2.  ````Line 2```` - change the value of ````neo4j.graphql.endpoint```` to the GraphQL endpoint running on the applications Neo4j database.
3.  ````Line 4```` - change the value of  ````graphql.schema```` to the path of the GraphQL schema file that will be uploaded to the database. The file path should be relative to the ````main```` folder in the project.
4.  ````Line 5```` - change the value of ````neo4j.authorization```` to the basic access authentication for your Neo4j database. (See the **Basic Access Authentication** section for instructions on how to generate this value).
5.  ````Line 9```` - this value is an all lowercase Boolean value to determine if GraphQL queries will be enabled for the application.
6.  ````Line 10```` - this value is an all lowercase Boolean value to determine if GraphQL mutations will be enabled for the application.

## Building
Before building the application locally, install the patched graphql-java artifact into your local Maven repository:

````mvn -f patches/graphql-java/pom.xml install````

This repackages graphql-java 21.5 with its shaded Guava upgraded to 33.7.2-jre to remediate CVE-2026-102554. Without this step the build fails to resolve `gov.nih.nci.bento.patched:graphql-java`. The Docker build and the Test workflow run this step automatically.

Then build the application as usual:

````mvn clean package````

This is a temporary workaround. Once a graphql-java release bundles Guava 33.7.2-jre or newer, remove the `patches/` folder and this step, and point `pom.xml` back at `com.graphql-java:graphql-java`.

## Basic Access Authentication
The basic access authentication value used in the ````application.properties```` file is of the form ````Basic <base64 encoding of username:password>````. To generate this value generate the base64 encoding of the username and password as shown below and append that to the String “Basic “.
    a
### Example

*   Username:````neo4j````
*   Password:````my_password````
*   Authorization Value:````Basic bmVvNGo6bXlfcGFzc3dvcmQ=````

### Generate base64 encoding in terminal/bash

````echo -n "neo4j:my_password" | base64````

### Generate base64 encoding in powershell

````[Convert]::ToBase64String([System.Text.Encoding]::ASCII.GetBytes("neo4j:my_password"))````
