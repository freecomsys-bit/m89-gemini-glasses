package com.parkjunuk.dreampark.web

import com.parkjunuk.dreampark.core.PhoneParts
import org.json.JSONObject

/**
 * The JavaScript the app runs inside its WebView.
 *
 * Every snippet is a self-contained expression that returns a short string, so the Kotlin side
 * decides what to do next and the whole flow can be logged step by step. Selectors follow the
 * live pages (checked 2026-12-04): the login form is `#ms_id` / `#ms_password` on
 * `/07membership/membership01.asp`; `인터넷예약` fetches `/include/reservation/reservation01.asp`
 * into the `#reserv` div, whose calendar is the table captioned `예약달력`, whose time table is
 * captioned `예약시간대`, and whose form is `formWait` (phone boxes `#a01_12`, `#a01_12_2`,
 * `#a01_12_3`, SMS code box `input[name=pin_no2]`).
 */
object DreamScripts {

    private fun js(value: String): String = JSONObject.quote(value)

    /** Reads the page state the engine branches on. Returns a JSON object as a string. */
    val PROBE: String = """
        (function(){
          try {
            var out = { url: location.href, login: false, loggedIn: false, points: null, panel: false,
                        waitDate: '', waitTime: '', smsVisible: false, code: '', phone: '',
                        agree: false, result: '', dates: [], slots: [], text: '' };
            var body = document.body ? (document.body.innerText || '') : '';
            out.text = body.replace(/\s+/g, ' ').slice(0, 400);
            out.login = !!(document.getElementById('ms_id') && document.getElementById('ms_password'));
            out.loggedIn = !out.login && body.indexOf('로그아웃') >= 0;
            var pm = body.match(/보유\s*하신\s*포인트\s*는?\s*([0-9,]+)\s*P/);
            if (!pm) pm = body.match(/보유\s*포인트[^0-9]{0,10}([0-9,]+)\s*P/);
            if (pm) out.points = parseInt(pm[1].replace(/,/g, ''), 10);
            if (/예약\s*신청이\s*완료/.test(body)) out.result = 'ok';
            var f = document.formWait;
            if (f) {
              if (f.wait_date) out.waitDate = String(f.wait_date.value || '');
              if (f.wait_time) out.waitTime = String(f.wait_time.value || '');
              var pin = document.querySelector('input[name=pin_no2]');
              if (pin) out.code = String(pin.value || '');
              var p1 = document.getElementById('a01_12');
              var p2 = document.getElementById('a01_12_2');
              var p3 = document.getElementById('a01_12_3');
              if (p1) out.phone = (p1.value || '') + '-' + ((p2 && p2.value) || '') + '-' + ((p3 && p3.value) || '');
              var sy = document.getElementById('sms_y');
              out.smsVisible = !!(sy && sy.style.display !== 'none');
            }
            var r = document.getElementById('reserv');
            // #reserv is a layer: its own box has no size, so its content is what tells us it is open.
            out.panel = !!(r && r.innerHTML.replace(/\s+/g, '').length > 100);
            var agree = document.getElementById('pop-reser-agree-internet');
            out.agree = !!(agree && !agree.hidden);
            var res = dpCalendar();
            if (res) {
              out.dates = res.cells;
              var tb = res.timeTable ? res.timeTable.tBodies[0] : null;
              if (tb) {
                for (var q = 0; q < tb.rows.length; q++) {
                  var cells = tb.rows[q].cells;
                  if (!cells || cells.length < 2) continue;
                  var timeTxt = (cells[0].innerText || '').replace(/\s+/g, ' ').trim();
                  var waitTxt = (cells[1].innerText || '').replace(/[^0-9]/g, '');
                  if (!/[0-9]/.test(timeTxt) || waitTxt === '') continue;
                  out.slots.push({ time: timeTxt, waiting: parseInt(waitTxt, 10), row: q,
                                   clickable: !!tb.rows[q].getElementsByTagName('a')[0] || /onclick/i.test(tb.rows[q].outerHTML) });
                }
              }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ error: String(e) }); }
          function dpCalendar() {
            var r = document.getElementById('reserv');
            if (!r) return null;
            var tables = r.getElementsByTagName('table'), cal = null, timeTable = null;
            for (var i = 0; i < tables.length; i++) {
              var cap = tables[i].caption ? tables[i].caption.textContent : '';
              if (!cal && cap.indexOf('예약달력') >= 0) cal = tables[i];
              if (!timeTable && cap.indexOf('예약시간대') >= 0) timeTable = tables[i];
            }
            if (!cal) return null;
            var body = document.body ? (document.body.innerText || '') : '';
            var tm = body.match(/오늘은\s*([0-9]{4})\s*[.\-]\s*([0-9]{1,2})\s*[.\-]\s*([0-9]{1,2})/);
            if (!tm) return null;
            var first = new Date(+tm[1], +tm[2] - 1, 1);
            var start = new Date(first.getFullYear(), first.getMonth(), 1 - first.getDay());
            var cells = cal.getElementsByTagName('td'), out = [];
            for (var k = 0; k < cells.length; k++) {
              var td = cells[k];
              var txt = (td.textContent || '').replace(/\s+/g, '');
              if (!/^[0-9]{1,2}${'$'}/.test(txt)) continue;
              var d = new Date(start.getFullYear(), start.getMonth(), start.getDate() + k);
              var ymd = '' + d.getFullYear() + ('0' + (d.getMonth() + 1)).slice(-2) + ('0' + d.getDate()).slice(-2);
              out.push({ ymd: ymd, day: d.getDate(), idx: k, clickable: !!td.getElementsByTagName('a')[0] || /onclick/i.test(td.outerHTML) });
            }
            return { cells: out, timeTable: timeTable };
          }
        })()
    """.trimIndent()

    fun login(id: String, password: String): String = """
        (function(){
          try {
            var i = document.getElementById('ms_id'), p = document.getElementById('ms_password');
            if (!i || !p) return 'no-form';
            i.value = ${js(id)};
            p.value = ${js(password)};
            if (i.dispatchEvent) { i.dispatchEvent(new Event('input', {bubbles:true})); p.dispatchEvent(new Event('input', {bubbles:true})); }
            if (typeof fncLogin === 'function') { fncLogin(); return 'submitted'; }
            var f = document.form;
            if (f) { f.action = '/07membership/login_ok.asp'; f.submit(); return 'posted'; }
            return 'no-submit';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** Opens the 인터넷예약 panel on the home page (the site's own `인터넷예약` menu target). */
    val OPEN_PANEL: String = """
        (function(){
          try {
            var r = document.getElementById('reserv');
            if (r && r.innerHTML.replace(/\s+/g, '').length > 100) return 'already';
            if (typeof xmlhttpPost_real === 'function') { xmlhttpPost_real('${DreamSite.RESERVATION_PANEL}', '16'); return 'opened'; }
            return 'no-opener';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** Clicks the target date in the reservation calendar (yyyyMMdd). */
    fun clickDate(ymd: String): String = """
        (function(){
          try {
            var r = document.getElementById('reserv');
            if (!r) return 'no-panel';
            var tables = r.getElementsByTagName('table'), cal = null;
            for (var i = 0; i < tables.length; i++) {
              var cap = tables[i].caption ? tables[i].caption.textContent : '';
              if (cap.indexOf('예약달력') >= 0) { cal = tables[i]; break; }
            }
            if (!cal) return 'no-calendar';
            var body = document.body ? (document.body.innerText || '') : '';
            var tm = body.match(/오늘은\s*([0-9]{4})\s*[.\-]\s*([0-9]{1,2})\s*[.\-]\s*([0-9]{1,2})/);
            if (!tm) return 'no-today';
            var first = new Date(+tm[1], +tm[2] - 1, +tm[3]);
            var start = new Date(first.getFullYear(), first.getMonth(), 1 - new Date(first.getFullYear(), first.getMonth(), 1).getDay());
            var cells = cal.getElementsByTagName('td');
            for (var k = 0; k < cells.length; k++) {
              var td = cells[k];
              var txt = (td.textContent || '').replace(/\s+/g, '');
              if (!/^[0-9]{1,2}${'$'}/.test(txt)) continue;
              var d = new Date(start.getFullYear(), start.getMonth(), start.getDate() + k);
              var cellYmd = '' + d.getFullYear() + ('0' + (d.getMonth() + 1)).slice(-2) + ('0' + d.getDate()).slice(-2);
              if (cellYmd !== '${ymd}') continue;
              var a = td.getElementsByTagName('a')[0];
              if (a) { a.click(); return 'clicked'; }
              if (/onclick/i.test(td.outerHTML)) { td.click(); return 'clicked'; }
              return 'not-clickable';
            }
            return 'not-found';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** Clicks one row of the 예약시간대 table by its time text, e.g. "11시대" or "11:00". */
    fun clickSlot(time: String): String = """
        (function(){
          try {
            var r = document.getElementById('reserv');
            if (!r) return 'no-panel';
            var tables = r.getElementsByTagName('table'), timeTable = null;
            for (var i = 0; i < tables.length; i++) {
              var cap = tables[i].caption ? tables[i].caption.textContent : '';
              if (cap.indexOf('예약시간대') >= 0) { timeTable = tables[i]; break; }
            }
            if (!timeTable) return 'no-table';
            var tb = timeTable.tBodies[0];
            if (!tb) return 'no-body';
            var want = ${js(time)}.replace(/\s+/g, '');
            for (var q = 0; q < tb.rows.length; q++) {
              var cells = tb.rows[q].cells;
              if (!cells || cells.length < 2) continue;
              var have = (cells[0].innerText || '').replace(/\s+/g, '');
              if (have !== want && have.indexOf(want) < 0) continue;
              var a = tb.rows[q].getElementsByTagName('a')[0];
              if (a) { a.click(); return 'clicked:' + have; }
              if (/onclick/i.test(tb.rows[q].outerHTML)) { tb.rows[q].click(); return 'clicked-row:' + have; }
              return 'not-clickable:' + have;
            }
            return 'not-found';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    fun fillPhone(parts: PhoneParts): String = """
        (function(){
          try {
            var a = document.getElementById('a01_12'), b = document.getElementById('a01_12_2'), c = document.getElementById('a01_12_3');
            if (!a) return 'no-phone';
            function set(el, v) {
              if (!el) return;
              el.value = v;
              if (el.dispatchEvent) { el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); }
            }
            set(a, ${js(parts.first)});
            set(b, ${js(parts.middle)});
            set(c, ${js(parts.last)});
            return 'filled';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** Presses `인증번호받기`; the club shows its "당첨 시 포인트 차감" layer first, and [AGREE] clears it. */
    val REQUEST_SMS: String = """
        (function(){
          try {
            var els = document.querySelectorAll('a, button, input[type=button], input[type=image], img');
            for (var i = 0; i < els.length; i++) {
              var el = els[i];
              var label = (el.innerText || '') + ' ' + (el.alt || '') + ' ' + (el.value || '');
              var onclick = (el.getAttribute('onclick') || '') + ' ' + (el.getAttribute('href') || '');
              if (label.indexOf('인증번호받기') >= 0 || onclick.indexOf('sms_send') >= 0) {
                el.click();
                return 'clicked:' + (label || onclick).replace(/\s+/g, ' ').slice(0, 40);
              }
            }
            return 'not-found';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** Agrees to the point-deduction notice, which the site shows before it sends the SMS. */
    val AGREE: String = """
        (function(){
          try {
            var pop = document.getElementById('pop-reser-agree-internet');
            if (!pop) return 'no-popup';
            var els = pop.querySelectorAll('a, button, input');
            for (var i = 0; i < els.length; i++) {
              var onClick = (els[i].getAttribute('onclick') || '');
              if (onClick.indexOf('pick_layerpopup_agree_internet_reservation') >= 0 && onClick.indexOf("'Y'") >= 0) { els[i].click(); return 'agreed'; }
            }
            for (var j = 0; j < els.length; j++) {
              var t = (els[j].innerText || '') + ' ' + (els[j].value || '');
              if (t.indexOf('동의') >= 0) { els[j].click(); return 'agreed-text'; }
            }
            return 'no-agree-button';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    fun fillCode(code: String): String = """
        (function(){
          try {
            var el = document.querySelector('input[name=pin_no2]');
            if (!el) return 'no-field';
            el.value = ${js(code)};
            if (el.dispatchEvent) { el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); }
            return 'filled';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /**
     * Submits the application. The site's own 예약신청 link posts formWait to phonecheck.asp in a
     * popup window; the app posts the same form in the current window instead, so the result page
     * stays readable and the automation can verify it.
     */
    val SUBMIT: String = """
        (function(){
          try {
            var f = document.formWait;
            if (!f) return 'no-form';
            var pin = document.querySelector('input[name=pin_no2]');
            if (!pin || !pin.value) return 'no-code';
            f.action = '/include/reservation/phonecheck.asp';
            f.target = '_self';
            f.method = 'post';
            f.submit();
            return 'submitted';
          } catch (e) { return 'error:' + e; }
        })()
    """.trimIndent()

    /** A crude text dump used only for the log when a step cannot find what it expects. */
    val PAGE_TEXT: String = """
        (function(){ try { return (document.body ? (document.body.innerText || '') : '').replace(/\s+/g, ' ').slice(0, 300); } catch (e) { return ''; } })()
    """.trimIndent()
}
