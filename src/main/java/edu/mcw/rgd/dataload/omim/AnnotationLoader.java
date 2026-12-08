package edu.mcw.rgd.dataload.omim;

import edu.mcw.rgd.datamodel.Gene;
import edu.mcw.rgd.datamodel.RgdId;
import edu.mcw.rgd.datamodel.XdbId;
import edu.mcw.rgd.datamodel.ontology.Annotation;
import edu.mcw.rgd.datamodel.ontologyx.Term;
import edu.mcw.rgd.datamodel.ontologyx.TermSynonym;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.Logger;

import java.util.*;

/**
 * @author mtutaj
 * @since 2/20/13
 */
public class AnnotationLoader {

    private OmimDAO dao = new OmimDAO();
    private int createdBy;
    private int refRgdId;
    private String deleteThresholdForStaleAnnotations;
    private String dataSource;
    private String evidenceCode;
    private String evidenceCodeForOrtho;

    private Logger log;
    private CounterPool counters;


    public void run(Logger log) throws Exception {

        Date dtStart = Utils.addHoursToDate(new Date(), -1);

        this.log = log;
        counters = new CounterPool();

        log.info("   "+dao.getConnectionInfo());

        // record the pre-pipeline annotation count before any inserts happen so that
        // ANNOTATIONS_COUNT_AT_END - ANNOTATIONS_COUNT_AT_BEGIN reflects INSERTED - DELETED
        counters.add("ANNOTATIONS_COUNT_AT_BEGIN", dao.getAnnotationCount(getRefRgdId(), getDataSource()));

        // load all active disease terms
        List<Term> terms = dao.getActiveRDOTerms();
        List<OmimAnnotRecord> records = new ArrayList<>(terms.size());

        for(Term term: terms) {

            OmimAnnotRecord rec = new OmimAnnotRecord();
            rec.term = term;

            records.add(rec);
        }

        // QC terms in parallel
        records.parallelStream().forEach( rec -> {
            try {
                findOmimIds(rec);
                createAnnotations(rec);
                qcAnnotations(rec);
                syncWithDb(rec);
            } catch(Exception e) {
                throw new RuntimeException(e);
            }
        });


        // at the end delete all obsolete annotations (annotations older than one day)
        dao.deleteObsoleteAnnotations(getCreatedBy(), dtStart, getDeleteThresholdForStaleAnnotations(), getRefRgdId(), getDataSource(), counters);

        log.info(counters.dumpAlphabetically());
    }

    void findOmimIds(OmimAnnotRecord rec) throws Exception {
        for(TermSynonym syn: dao.getTermSynonyms(rec.term.getAccId()) ) {
            // skip phenotypic series: MIM:PSxxxxx
            if( syn.getName().startsWith("MIM:") && !syn.getName().startsWith("MIM:PS")) {
                // skip any zeroes
                try {
                    int omimId = Integer.parseInt(syn.getName().substring(4).trim());

                    // convert MIM phenotypic ids into MIM gene ids
                    List<Integer> omimGeneIds = dao.getOmimGenesForOmimPhenotype(omimId);
                    if( !omimGeneIds.isEmpty() ) {
                        if (rec.phenotypeMimIdsByGeneMimId == null) {
                            rec.phenotypeMimIdsByGeneMimId = new HashMap<>();
                        }
                        for( Integer omimGeneId: omimGeneIds ) {
                            rec.phenotypeMimIdsByGeneMimId.computeIfAbsent(Integer.toString(omimGeneId), k -> new HashSet<>()).add(omimId);
                        }
                    }
                } catch(NumberFormatException e) {
                    log.warn("*** WARN: INVALID MIM ID: "+syn.getName()+" for "+rec.term.getAccId());
                }
            }
        }
    }

    void createAnnotations(OmimAnnotRecord rec) throws Exception {
        if( rec.phenotypeMimIdsByGeneMimId==null )
            return;
        rec.annots = new ArrayList<>();

        for( Map.Entry<String, Set<Integer>> entry: rec.phenotypeMimIdsByGeneMimId.entrySet() ) {

            String omimGeneId = entry.getKey();

            // the qualifier is determined by the phenotypes of the term's MIM ids linked to this gene,
            // not by the phenotype of the gene: a gene could be linked to multiple phenotypes,
            // some of them being susceptibilities and some not
            Set<String> qualifiers = new HashSet<>();
            for( int phenotypeMimId: entry.getValue() ) {
                qualifiers.add(getQualifier(phenotypeMimId));
            }

            for( XdbId xdbId: dao.getXdbIdsForOmimId(omimGeneId) ) {

                Gene gene = dao.getGene(xdbId.getRgdId());
                List<Gene> orthologs = dao.getActiveOrthologs(xdbId.getRgdId());

                for( String qualifier: qualifiers ) {

                    Annotation ann = new Annotation();
                    ann.setAnnotatedObjectRgdId(xdbId.getRgdId());
                    ann.setAspect("D");
                    ann.setCreatedBy(getCreatedBy());
                    ann.setDataSrc(getDataSource());
                    ann.setEvidence(getEvidenceCode());
                    ann.setLastModifiedBy(getCreatedBy());
                    ann.setLastModifiedDate(ann.getCreatedDate());
                    ann.setTerm(rec.term.getTerm());
                    ann.setTermAcc(rec.term.getAccId());
                    ann.setRefRgdId(getRefRgdId());
                    ann.setQualifier(qualifier);
                    ann.setRgdObjectKey(RgdId.OBJECT_KEY_GENES);
                    ann.setObjectName(gene.getName());
                    ann.setObjectSymbol(gene.getSymbol());
                    insertAnnotation(ann, rec.annots);

                    // create orthologous annotations
                    for( Gene ortholog: orthologs ) {

                        Annotation annOrtho = (Annotation) ann.clone();
                        annOrtho.setAnnotatedObjectRgdId(ortholog.getRgdId());
                        annOrtho.setEvidence(getEvidenceCodeForOrtho());
                        annOrtho.setWithInfo("RGD:"+xdbId.getRgdId());
                        annOrtho.setObjectName(ortholog.getName());
                        annOrtho.setObjectSymbol(ortholog.getSymbol());
                        insertAnnotation(annOrtho, rec.annots);
                    }
                }
            }
        }
    }

    // 'susceptibility' if the phenotype of the given MIM id is a susceptibility, null otherwise
    String getQualifier(int phenotypeMimId) throws Exception {
        String phenotype = Utils.defaultString(dao.getOmimPhenotype(Integer.toString(phenotypeMimId))).toLowerCase();
        return phenotype.contains("susceptibility") ? "susceptibility" : null;
    }

    void insertAnnotation( Annotation ann, List<Annotation> annots ) {

        // ensure the annotation to be inserted is not a duplicate annotation
        // (duplicate annotations will have the same unique key:
        // TERM_ACC+ANNOTATED_OBJECT_RGD_ID+REF_RGD_ID+EVIDENCE+WITH_INFO+QUALIFIER+XREF_SOURCE+QUALIFIER2+ASSOCIATED_WITH
        if( !isAnnotationDuplicate(ann, annots) ) {
            annots.add(ann);
        }
    }

    // unique annotations will have different unique keys:
    // TERM_ACC+ANNOTATED_OBJECT_RGD_ID+REF_RGD_ID+EVIDENCE+WITH_INFO+QUALIFIER+XREF_SOURCE+QUALIFIER2+ASSOCIATED_WITH
    boolean isAnnotationDuplicate( Annotation ann, List<Annotation> annots ) {

        for( Annotation ann2: annots ) {
            if( !Utils.intsAreEqual(ann.getAnnotatedObjectRgdId(), ann2.getAnnotatedObjectRgdId()) )
                continue;
            if( !Utils.intsAreEqual(ann.getRefRgdId(), ann2.getRefRgdId()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getTermAcc(), ann2.getTermAcc()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getEvidence(), ann2.getEvidence()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getWithInfo(), ann2.getWithInfo()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getQualifier(), ann2.getQualifier()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getXrefSource(), ann2.getXrefSource()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getQualifier2(), ann2.getQualifier2()) )
                continue;
            if( !Utils.stringsAreEqual(ann.getAssociatedWith(), ann2.getAssociatedWith()) )
                continue;

            // all nine conditions are satisfied -- new annotation is a duplicate
            return true;
        }

        // no duplicate annotations found
        return false;
    }

    void qcAnnotations(OmimAnnotRecord rec) throws Exception {
        if( rec.annots==null )
            return;
        rec.annotsForInsert = new ArrayList<>();
        rec.annotsForUpdate = new ArrayList<>();

        for( Annotation ann: rec.annots ) {
            Annotation annotInRgd = dao.getAnnotation(ann);
            if( annotInRgd==null )
                rec.annotsForInsert.add(ann);
            else
                rec.annotsForUpdate.add(annotInRgd);
        }
    }

    void syncWithDb( OmimAnnotRecord rec ) throws Exception {

        if( rec.annotsForInsert!=null ) {
            for( Annotation ann: rec.annotsForInsert ) {
                dao.insertAnnotation(ann);
                counters.increment("ANNOTATIONS_INSERTED");
            }
        }

        if( rec.annotsForUpdate!=null ) {
            for( Annotation ann: rec.annotsForUpdate ) {
                dao.updateLastModified(ann);
                counters.increment("ANNOTATIONS_MATCHING");
            }
        }
    }

    public void setCreatedBy(int createdBy) {
        this.createdBy = createdBy;
    }

    public int getCreatedBy() {
        return createdBy;
    }

    public void setRefRgdId(int refRgdId) {
        this.refRgdId = refRgdId;
    }

    public int getRefRgdId() {
        return refRgdId;
    }

    public void setDeleteThresholdForStaleAnnotations(String deleteThresholdForStaleAnnotations) {
        this.deleteThresholdForStaleAnnotations = deleteThresholdForStaleAnnotations;
    }

    public String getDeleteThresholdForStaleAnnotations() {
        return deleteThresholdForStaleAnnotations;
    }

    public void setDataSource(String dataSource) {
        this.dataSource = dataSource;
    }

    public String getDataSource() {
        return dataSource;
    }

    public String getEvidenceCode() {
        return evidenceCode;
    }

    public void setEvidenceCode(String evidenceCode) {
        this.evidenceCode = evidenceCode;
    }

    public String getEvidenceCodeForOrtho() {
        return evidenceCodeForOrtho;
    }

    public void setEvidenceCodeForOrtho(String evidenceCodeForOrtho) {
        this.evidenceCodeForOrtho = evidenceCodeForOrtho;
    }

    class OmimAnnotRecord {

        Term term;
        // gene MIM ids associated with the term, together with the term's phenotype MIM ids that link them
        Map<String, Set<Integer>> phenotypeMimIdsByGeneMimId;
        List<Annotation> annots;
        List<Annotation> annotsForInsert;
        List<Annotation> annotsForUpdate;
    }
}
