/**
 * 구글 시트 + Apps Script 웹앱 (선택 사항).
 *
 * 두 가지 일을 합니다.
 *   1) 발신 목록·결과 연동  — action=list, action=results
 *   2) 문자 대기열 연동     — action=sms_queue, action=sms_result, action=sms_enqueue
 *  참고: 실제 '의정 자동 컨택 관리' 시트에 붙어 있는 운영 스크립트는 이 파일보다 기능이 많다.
 *        (LockService 락, 문자 만료/발송중 정리, health, sheet_read+ sms_sent_map, add_lead,
 *         add_optout/수신거부목록, expected_status 조건부 sheet_update)
 *
 * 설치
 *   1) 구글 시트를 만들고 첫 탭 A열=이름, B열=전화번호 로 목록을 채운다.
 *   2) 문자 대기열을 쓸 때는 'SMS대기' 탭을 만들고 1행에 아래 머리글을 넣는다.
 *      A 대기ID | B 연락처 | C 고객명 | D 종류 | E 문자내용 | F 상태 | G 요청시각 | H 발송시각 | I 메모 | J 담당자(선택)
 *   3) 확장 프로그램 > Apps Script 에서 이 코드를 붙여넣는다.
 *   4) 배포 > 새 배포 > 유형: 웹 앱, 실행: 나, 액세스: 링크가 있는 모든 사용자.
 *      이미 배포한 웹앱이 있으면 [배포 관리] > 편집 > 버전: 새 버전 으로 올리면 주소(/exec)가 그대로 유지된다.
 *   5) 나온 웹 앱 URL(/exec)을 앱의 [시트 주소] 에 붙여넣는다.
 *
 * 주의: 웹 앱 URL을 알면 누구나 목록을 읽을 수 있다. 실제 고객 전화번호가 들어 있는 시트라면
 *       URL을 공개된 곳(저장소·블로그·채팅방)에 올리지 않는다.
 */

var SMS_TAB = 'SMS대기';

/**
 * 빈 값이면 이 스크립트가 붙어 있는 시트를 쓴다(시트에서 [확장 프로그램 > Apps Script]로 연 경우).
 * 시트와 붙어 있지 않은 독립 스크립트로 만들었다면 여기에 시트 ID를 넣는다.
 */
var SPREADSHEET_ID = '';

function ss_() {
  return SPREADSHEET_ID ? SpreadsheetApp.openById(SPREADSHEET_ID) : SpreadsheetApp.getActiveSpreadsheet();
}

var SMS_HEADER = [
  '대기ID', '연락처', '고객명', '종류', '문자내용', '상태', '요청시각', '발송시각', '메모', '담당자'
];

// 담당자(J열)가 비어 있는 옛 행은 이 이름으로 본다. 앱이 assignee= 를 안 보내면 예전처럼 전체를 돌려준다.
var SMS_DEFAULT_ASSIGNEE = '옥기주';

function doGet(e) {
  var action = (e && e.parameter && e.parameter.action) || 'list';
  try {
    if (action === 'list') {
      return jsonOut(listTargets_());
    }
    if (action === 'sms_queue') {
      var limit = Number((e && e.parameter && e.parameter.limit) || 5);
      var assignee = (e && e.parameter && e.parameter.assignee) || '';
      return jsonOut(smsQueue_(isNaN(limit) ? 5 : limit, assignee));
    }
    return jsonOut({ ok: false, error: 'unknown action: ' + action });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

function doPost(e) {
  var body = {};
  try {
    body = JSON.parse(e.postData.contents);
  } catch (err) {
    return jsonOut({ ok: false, error: 'invalid json' });
  }
  try {
    if (body.action === 'results') {
      appendResults_(body.results || []);
      return jsonOut({ ok: true });
    }
    if (body.action === 'sms_result') {
      return jsonOut(smsResult_(body));
    }
    if (body.action === 'sms_enqueue') {
      return jsonOut(smsEnqueue_(body.jobs || [], body.assignee || ''));
    }
    return jsonOut({ ok: false, error: 'unknown action: ' + body.action });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

// ---- 발신 목록 / 결과 ----

function listTargets_() {
  var sheet = ss_().getSheets()[0];
  var values = sheet.getDataRange().getValues();
  var out = [];
  for (var i = 0; i < values.length; i++) {
    var name = String(values[i][0] || '').trim();
    var number = String(values[i][1] || '').trim();
    if (!number) continue;
    if (i === 0 && !/\d/.test(number)) continue; // 머리글 건너뛰기
    out.push({ name: name, number: number });
  }
  return out;
}

function appendResults_(results) {
  var ss = ss_();
  var name = '발신결과';
  var sheet = ss.getSheetByName(name) || ss.insertSheet(name);
  if (sheet.getLastRow() === 0) {
    sheet.appendRow(['시각', '이름', '전화번호', '결과', '메모']);
  }
  var now = new Date();
  results.forEach(function (item) {
    sheet.appendRow([now, item.name || '', item.number || '', item.status || '', item.note || '']);
  });
}

// ---- 문자 대기열 ----

/** 'SMS대기' 탭을 가져오고, 없으면 머리글까지 만들어 준다. */
function smsSheet_() {
  var ss = ss_();
  var sheet = ss.getSheetByName(SMS_TAB);
  if (!sheet) {
    sheet = ss.insertSheet(SMS_TAB);
    sheet.appendRow(SMS_HEADER);
    sheet.setFrozenRows(1);
  }
  return sheet;
}

/**
 * 대기 중인 문자를 가져온다. 상태가 비어 있거나 '대기' 인 행만.
 * assignee 가 있으면 J열 담당자가 같은 행만 돌려준다(빈 옛 행은 SMS_DEFAULT_ASSIGNEE).
 * assignee 가 없으면 예전 앱(v1.3.2 이하)처럼 전체 대기 행을 돌려준다.
 * 응답: { ok:true, jobs:[{id, number, name, type, text, assignee}] }
 */
function smsQueue_(limit, assignee) {
  var sheet = smsSheet_();
  var last = sheet.getLastRow();
  if (last < 2) return { ok: true, jobs: [] };

  var wantAssignee = String(assignee || '').trim();
  var values = sheet.getRange(2, 1, last - 1, SMS_HEADER.length).getValues();
  var jobs = [];
  for (var i = 0; i < values.length && jobs.length < limit; i++) {
    var row = values[i];
    var status = String(row[5] || '').trim();
    if (status !== '' && status !== '대기') continue;
    var number = String(row[1] || '').trim();
    var text = String(row[4] || '').trim();
    if (!number || !text) continue;
    var rowAssignee = String(row[9] || '').trim() || SMS_DEFAULT_ASSIGNEE;
    if (wantAssignee && rowAssignee !== wantAssignee) continue;
    jobs.push({
      id: String(row[0] || '').trim(),
      number: number,
      name: String(row[2] || '').trim(),
      type: String(row[3] || '').trim(),
      text: text,
      assignee: rowAssignee
    });
  }
  return { ok: true, jobs: jobs };
}

/**
 * 앱이 보내 준 처리 결과를 기록한다.
 * body: {id, status: sending|sent|failed, note}
 */
function smsResult_(body) {
  var sheet = smsSheet_();
  var id = String(body.id || '').trim();
  if (!id) return { ok: false, error: 'id 가 없습니다' };

  var last = sheet.getLastRow();
  if (last < 2) return { ok: false, error: '대기열이 비어 있습니다' };
  var ids = sheet.getRange(2, 1, last - 1, 1).getValues();
  for (var i = 0; i < ids.length; i++) {
    if (String(ids[i][0]).trim() !== id) continue;
    var row = i + 2;
    var status = String(body.status || '').trim();
    var label = status === 'sent' ? '발송완료' : (status === 'failed' ? '실패' : (status === 'sending' ? '발송중' : status));
    sheet.getRange(row, 6).setValue(label);
    if (status === 'sent' || status === 'failed') {
      sheet.getRange(row, 8).setValue(new Date());
    }
    if (body.note) {
      sheet.getRange(row, 9).setValue(String(body.note));
    }
    return { ok: true, row: row };
  }
  return { ok: false, error: 'id 를 찾지 못했습니다: ' + id };
}

/**
 * 문자를 대기열에 넣는다. (서버·자동화에서 호출)
 * body: {jobs:[{number, name, type, text, assignee}], assignee}  → 각 행에 대기ID 를 만들어 기록
 * 담당자(assignee)를 안 보내면 '옥기주' 로 기록한다.
 */
function smsEnqueue_(jobs, topAssignee) {
  if (!jobs || !jobs.length) return { ok: false, error: 'jobs 가 없습니다' };
  var sheet = smsSheet_();
  var now = new Date();
  var rows = [];
  jobs.forEach(function (job) {
    var number = String(job.number || '').trim();
    var text = String(job.text || '').trim();
    if (!number || !text) return;
    var id = Utilities.getUuid().replace(/-/g, '').substring(0, 12);
    var assignee = String(job.assignee || job['담당자'] || topAssignee || '').trim() || SMS_DEFAULT_ASSIGNEE;
    rows.push([id, number, job.name || '', job.type || '', text, '대기', now, '', '', assignee]);
  });
  if (!rows.length) return { ok: false, error: '유효한 job 이 없습니다' };
  sheet.getRange(sheet.getLastRow() + 1, 1, rows.length, SMS_HEADER.length).setValues(rows);
  return { ok: true, added: rows.length, ids: rows.map(function (r) { return r[0]; }) };
}

function jsonOut(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
