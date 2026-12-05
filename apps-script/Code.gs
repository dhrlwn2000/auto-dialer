/**
 * 구글 시트 + Apps Script 웹앱 예시 (선택 사항).
 *
 * 1) 구글 시트를 만들고 A열=이름, B열=전화번호 로 목록을 채운다.
 * 2) 확장 프로그램 > Apps Script 에서 이 코드를 붙여넣는다.
 * 3) 배포 > 새 배포 > 유형: 웹 앱, 실행: 나, 액세스: 링크가 있는 모든 사용자.
 * 4) 배포 후 나온 웹 앱 URL(/exec)을 앱의 [구글 시트 연동]에 붙여넣는다.
 *
 * 주의: 웹 앱 URL을 알면 누구나 목록을 읽을 수 있다. 실제 고객 전화번호를 넣는 시트라면
 *       배포 액세스를 '링크가 있는 모든 사용자'로 두지 말고, 별도 시트/테스트용 번호로만 확인한다.
 */

function doGet(e) {
  var action = (e && e.parameter && e.parameter.action) || 'list';
  if (action === 'list') {
    return jsonOut(listTargets_());
  }
  return jsonOut({ ok: false, error: 'unknown action: ' + action });
}

function doPost(e) {
  var body = {};
  try {
    body = JSON.parse(e.postData.contents);
  } catch (err) {
    return jsonOut({ ok: false, error: 'invalid json' });
  }
  if (body.action === 'results') {
    appendResults_(body.results || []);
    return jsonOut({ ok: true });
  }
  return jsonOut({ ok: false, error: 'unknown action' });
}

function listTargets_() {
  var sheet = SpreadsheetApp.getActiveSpreadsheet().getSheets()[0];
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
  var ss = SpreadsheetApp.getActiveSpreadsheet();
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

function jsonOut(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
