package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.knowledge.SearchText;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** 등록 필드 질문에서만 원천 이름표·typed 값·버전 관계를 함께 검증합니다. 원본 선택 번호를 바꾸지 않습니다. */
public final class VerifiedRegistrationFields {
    private VerifiedRegistrationFields() {}
    private static final String TOOL="tc.eqp.readRegistration";
    private static final List<String> BASIC=List.of("eqpId","commInterface","commMode","eqpPort","enabled","appliedParamVersion","lineCode","lineName","modelName","modelVersion","status","heartbeatInterval","logRetentionDays","PORTCOUNT","PROCESS_TYPE","portId","portState");
    private static final Map<String,List<String>> ALIASES=Map.of(
        "eqpPort",List.of("통신 포트 번호","설비 포트","포트 번호","포트"),
        "heartbeatInterval",List.of("하트비트 간격","하트비트 주기"),
        "logRetentionDays",List.of("로그 보관 기간","로그 보관 일수"));
    private static final Pattern LINE=Pattern.compile("^([^\\n]*?)\\(([A-Za-z][A-Za-z0-9]*)\\): (.*)$");
    public record Projection(List<GroundedAnswer.Sentence> sentences,boolean complete) {
        public Projection {sentences=List.copyOf(sentences);}
    }
    private record Owner(String ref,String section,boolean root) {}
    private record Field(int number,String key,String label,String line,JsonNode value,Owner owner) {
        String ownedLine(){return owner.root()?line:"["+owner.section()+"] "+line;}
    }
    /** 생산자의 ref와 첫 구획을 함께 보존합니다. 같은 status 키라도 소유 개체를 바꾸지 않습니다. */
    private static Owner owner(EvidenceUnit unit,String subject) {
        String ref=unit.location().path("ref").asString("");
        String path=ref.equals(subject)?"":ref.startsWith(subject+":")?ref.substring(subject.length()+1):null;
        if(path==null)return null;
        String section=switch(path) {
            case "" -> "설비 등록 정보";
            case "line" -> "등록 라인";
            case "model" -> "등록 모델";
            case "hsms" -> "HSMS 통신 설정";
            case "socket" -> "SOCKET 통신 설정";
            case "plc" -> "PLC 통신 설정";
            case "log-policy" -> "로그 정책";
            case "gateway-jar" -> "Gateway JAR 등록 정보";
            case "business-jar" -> "Business JAR 등록 정보";
            default -> path.matches("parameter:[^:]+")?"설비 파라미터":path.matches("parameter-version:[^:]+")?"설비 파라미터 버전":path.matches("port:[^:]+")?"설비 포트":null;
        };
        return section!=null&&unit.body().lines().findFirst().orElse("").equals("["+section+"]")?new Owner(ref,section,path.isEmpty()):null;
    }

    public static boolean bound(EvidenceUnit unit,List<EvidenceUnit> units,String subject) {
        if(subject==null||!unit.sourceType().equals("SYSTEM")||!unit.location().path("toolId").asString("").equals(TOOL)
                ||unit.values()==null||!unit.values().isObject()||unit.observedAt()==null
                ||!Objects.equals(unit.observedAt(),unit.location().path("observedAt").asString(null)))return false;
        String ref=unit.location().path("ref").asString("");
        if(!(ref.equals(subject)||ref.startsWith(subject+":"))
                ||unit.body().lines().noneMatch(line->line.equals("조회 조건 > 설비(eqp): "+subject))
                ||unit.values().has("eqpId")&&!unit.values().path("eqpId").asString("").equals(subject))return false;
        return ref.equals(subject)||units.stream().anyMatch(root->root.sourceType().equals("SYSTEM")
            &&root.location().path("ref").asString("").equals(subject)&&root.location().path("toolId").asString("").equals(TOOL)
            &&Objects.equals(root.stepId(),unit.stepId())&&Objects.equals(root.observedAt(),unit.observedAt())
            &&root.body().lines().anyMatch(line->line.equals("조회 조건 > 설비(eqp): "+subject)));
    }
    private static List<Field> fields(List<EvidenceUnit> units,String subject) {
        var result=new ArrayList<Field>();
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);if(!bound(unit,units,subject)||!Set.of("SUCCESS","PARTIAL","STALE").contains(unit.status()))continue;
            var owner=owner(unit,subject);if(owner==null)continue;
            var seen=new HashSet<String>();var duplicate=new HashSet<String>();
            for(String line:unit.body().split("\n")) {
                var m=LINE.matcher(line);if(!m.matches())continue;String key=m.group(2);if(!seen.add(key))duplicate.add(key);
                var value=unit.values().get(key);if(value==null||value.isNull()||!value.isValueNode()||value.asString("").equals("UNKNOWN"))continue;
                String raw=value.isString()?value.asString():value.toString();if(!raw.equals(m.group(3)))continue;
                result.add(new Field(i+1,key,m.group(1),line,value,owner));
            }
            final int number=i+1;result.removeIf(f->f.number()==number&&duplicate.contains(f.key()));
        }
        return result;
    }
    private static String compact(String text){return SearchText.normalize(text).replaceAll("\\s+","");}
    /** 버전만 남은 구획은 같은 대상·단계의 현재 요구에 단일 파라미터 이름이 있을 때만 연결합니다. */
    public static Optional<Projection> project(String request,String subject,List<EvidenceUnit> units,String context) {
        var direct=project(request,subject,units);if(direct.isPresent()||request==null||context==null)return direct;
        if(!compact(request).matches("\\d{2}\\.\\d{2}\\.\\d{2}\\.\\d{4}버전(?:의)?값(?:을|은|는)?(?:알려주세요|알려줘)?[.?!]?"))return direct;
        var names=List.of("PORTCOUNT","PROCESS_TYPE").stream().filter(name->SearchText.containsExact(context,name)).toList();
        return names.size()==1?project(request+" "+names.getFirst(),subject,units):Optional.empty();
    }
    public static Optional<Projection> project(String request,String subject,List<EvidenceUnit> units) {
        if(request==null||subject==null)return Optional.empty();var fields=fields(units,subject);if(fields.isEmpty())return Optional.empty();
        // 읽기 요청의 종결 문법은 기본정보와 개별 필드에 공통 적용합니다. 남은 명사·동작 요구는 버리지 않습니다.
        String rest=compact(request).replace(compact(subject),"").replaceAll("(?:(?:알려|보여)(?:줘|주세요|주십시오)|(?:조회|정리)(?:해|해주세요|해주십시오))[.?!]?$","");
        boolean basic=rest.matches("(?:설비)?(?:의|에)?(?:등록된|등록)?정보(?:를)?");
        var wanted=new LinkedHashSet<String>();if(basic)wanted.addAll(BASIC);
        else {
            var aliases=new TreeMap<String,String>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
            for(var f:fields)if(!Set.of("paramValue","paramVersion","paramName").contains(f.key())) {
                aliases.put(compact(f.key()),f.key());
                // 모델의 일반 '상태' 이름표를 설비 운영 상태 요구로 빌려 쓰지 않습니다.
                if(f.owner().root()||!f.key().equals("status"))aliases.put(compact(f.label()),f.key());
                if(!f.owner().root()) {
                    aliases.put(compact(f.owner().section()+" "+f.label()),f.key());
                    aliases.put(compact(f.owner().section().replaceFirst("^등록 ","")+" "+f.label()),f.key());
                }
            }
            ALIASES.forEach((key,values)->values.forEach(alias->aliases.put(compact(alias),key)));
            for(String name:List.of("PORTCOUNT","PROCESS_TYPE"))aliases.put(compact(name),name);
            for(var alias:aliases.entrySet())if(rest.contains(alias.getKey())){wanted.add(alias.getValue());rest=rest.replace(alias.getKey(),"");}
            // 명시된 등록 버전은 비교 범위이며 현재 적용 여부와 별개입니다.
            rest=rest.replaceAll("\\d{2}\\.\\d{2}\\.\\d{2}\\.\\d{4}","");
            rest=rest.replaceAll("(?:설정해둔|통신|설비|파라미터|적용|그버전|버전|구분해서|알려주세요|알려줘|알려주십시오|몇번인가요|몇번|인가요|값|번호|및|그리고|와|과|에서|의|에|은|는|이|가|을|를|[?.!,])","");
            if(wanted.isEmpty()||!rest.isEmpty())return Optional.empty();
        }
        var sentences=new ArrayList<GroundedAnswer.Sentence>();var satisfied=new HashSet<String>();
        var roots=fields.stream().filter(f->f.key().equals("appliedParamVersion")&&units.get(f.number()-1).location().path("ref").asString("").equals(subject)).toList();
        Field applied=roots.size()==1?roots.getFirst():null;
        var versions=new LinkedHashSet<String>();var vm=Pattern.compile("\\d{2}\\.\\d{2}\\.\\d{2}\\.\\d{4}").matcher(request);while(vm.find())versions.add(vm.group());
        boolean valid=true;
        for(String key:wanted) {
            if(Set.of("PORTCOUNT","PROCESS_TYPE").contains(key)) {
                if(applied==null){valid=false;continue;}
                var expected=versions.isEmpty()?Set.of(applied.value().asString()):versions;
                if(request.contains("적용")&&!versions.isEmpty()&&!expected.equals(Set.of(applied.value().asString()))){valid=false;continue;}
                for(String version:expected) {
                    var rows=fields.stream().filter(f->f.key().equals("paramName")&&f.value().asString("").equals(key))
                        .filter(f->units.get(f.number()-1).values().path("paramVersion").asString("").equals(version)).toList();
                    if(rows.size()!=1){valid=false;continue;}var name=rows.getFirst();
                    var pair=fields.stream().filter(f->f.number()==name.number()&&f.key().equals("paramValue")).toList();
                    var ver=fields.stream().filter(f->f.number()==name.number()&&f.key().equals("paramVersion")).toList();
                    if(pair.size()!=1||ver.size()!=1||!Objects.equals(units.get(name.number()-1).stepId(),units.get(applied.number()-1).stepId())){valid=false;continue;}
                    String text=subject+" "+name.ownedLine()+", "+ver.getFirst().line()+", "+pair.getFirst().line();
                    var numbers=new TreeSet<Integer>();numbers.add(name.number());
                    if(versions.isEmpty()){text=subject+" "+applied.ownedLine()+", "+name.ownedLine()+", "+ver.getFirst().line()+", "+pair.getFirst().line();numbers.add(applied.number());}
                    sentences.add(new GroundedAnswer.Sentence(text,List.copyOf(numbers)));satisfied.add(key);
                }
            }else {
                var rows=fields.stream().filter(f->f.key().equals(key)).filter(f->!key.equals("commInterface")||units.get(f.number()-1).location().path("ref").asString("").equals(subject)).toList();
                if(rows.size()!=1){valid=false;continue;}var f=rows.getFirst();
                sentences.add(new GroundedAnswer.Sentence(subject+" "+f.ownedLine(),List.of(f.number())));satisfied.add(key);
            }
        }
        return Optional.of(new Projection(sentences,valid&&satisfied.containsAll(wanted)));
    }
    /** 구조 필드를 원문처럼 인용할 때 하위 소유 구획을 생략하거나 바꾼 문장은 인증하지 않습니다. */
    public static boolean ownershipMatches(String text,List<Integer> numbers,List<EvidenceUnit> units) {
        for(int number:numbers) {
            var unit=units.get(number-1);if(!unit.sourceType().equals("SYSTEM")||!unit.location().path("toolId").asString("").equals(TOOL))continue;
            String prefix="조회 조건 > 설비(eqp): ";
            var subjects=unit.body().lines().filter(line->line.startsWith(prefix)).map(line->line.substring(prefix.length())).toList();
            // 구형 단일 설비 원천에는 하위 소유 구획이 없습니다. 기존 직접 필드 계약을 유지합니다.
            if(subjects.size()!=1){if(unit.location().path("ref").asString("").contains(":"))return false;continue;}
            String subject=subjects.getFirst();var sourceOwner=owner(unit,subject);
            for(String line:unit.body().split("\n")) {
                var field=LINE.matcher(line);if(!field.matches()||!text.contains(field.group(1)+"("+field.group(2)+"): "))continue;
                int fieldAt=text.indexOf(line);if(fieldAt<0)return false;
                int end=fieldAt+line.length();if(end<text.length()&&!text.startsWith(", ",end))return false;
                int open=text.lastIndexOf("[",fieldAt),close=open<0?-1:text.indexOf("]",open);
                if(!bound(unit,units,subject)||sourceOwner==null||!sourceOwner.root()&&(open<0||close<0||close>=fieldAt||!text.substring(open,close+1).equals("["+sourceOwner.section()+"]")))return false;
            }
        }
        return true;
    }
    /** 일반 서술의 단어 일치 대신 동일한 구조 검증 결과와 문장·원본 인용 쌍을 대조합니다. */
    public static boolean covers(String request,String subject,List<EvidenceUnit> units,List<GroundedAnswer.Sentence> sentences) {
        return project(request,subject,units).filter(p->p.complete()&&!p.sentences().isEmpty()&&sentences.containsAll(p.sentences())).isPresent();
    }
    public static boolean covers(String request,String subject,List<EvidenceUnit> units,List<GroundedAnswer.Sentence> sentences,String context) {
        return project(request,subject,units,context).filter(p->p.complete()&&!p.sentences().isEmpty()&&sentences.containsAll(p.sentences())).isPresent();
    }
}
