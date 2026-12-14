/* 优惠券和订单页面。应用路由切换时调用 dispose，释放计时器并作废旧分页请求。 */
function createOrderViews({ $, api, esc, toast, fmtTime, createPagedList, renderLoginPrompt, loggedIn }) {
  var countdownTimer, refundTimer;
  var pending = new Set();

  /* 优惠券金额的单位是「分」 */
  function fenMoney(fen) {
    if (fen == null) return '-';
    var v = Number(fen) / 100;
    return v % 1 === 0 ? String(v) : v.toFixed(1);
  }
  /* 后端金额（余额、券面额、实付）统一用「分」，展示时除以 100 保留两位 */
  function fen2yuan(value) {
    if (value == null) return '-';
    return (Number(value) / 100).toFixed(2);
  }
  function renderVouchers(list) {
    clearInterval(countdownTimer);
    var box = $('#voucherBox');
    if (!box) return;
    if (!list.length) { box.innerHTML = '<div class="muted">这家店暂时没有优惠券</div>'; return; }

    box.innerHTML = list.map(function (v) {
      var isSeckill = v.type === 1;
      var percent = isSeckill ? Math.max(0, Math.min(100, Math.round((v.stock || 0) / 1))) : 100;
      return '<div class="coupon" data-id="' + esc(v.id) + '" data-type="' + esc(v.type) + '">' +
        '<div class="val">¥' + fenMoney(v.payValue) + '<small>省' + fenMoney((v.actualValue || 0) - (v.payValue || 0)) + '</small></div>' +
        '<div class="info">' +
          '<b>' + esc(v.title || '代金券') + '</b>' +
          '<div class="muted">' + esc(v.subTitle || v.rules || '') + '</div>' +
          (isSeckill
            ? '<div class="progress"><i style="width:' + Math.min(100, percent) + '%"></i></div>' +
              '<div class="muted">剩余 ' + (v.stock || 0) + ' 张 · <span class="countdown" data-end="' + esc(v.endTime || '') + '">—</span></div>'
            : '<div class="muted">到店出示即可</div>') +
        '</div>' +
        (isSeckill
          ? '<button class="btn primary" data-seckill="' + esc(v.id) + '"' + ((v.stock || 0) <= 0 ? ' disabled' : '') + '>' +
            ((v.stock || 0) <= 0 ? '已抢光' : '抢购') + '</button>'
          : '<span class="tag">可用</span>') +
      '</div>';
    }).join('');

    box.querySelectorAll('[data-seckill]').forEach(function (btn) {
      btn.onclick = function () {
        var id = btn.dataset.seckill;
        btn.disabled = true;
        api.post('/voucher-order/seckill/' + id)
          .then(function (orderId) { btn.textContent = '已提交'; toast('抢购已提交，订单号 ' + orderId); })
          .catch(function (e) { toast(e.message); btn.disabled = false; });
      };
    });

    startCountdown(box);
  }

  function startCountdown(root) {
    var nodes = root.querySelectorAll('.countdown');
    if (!nodes.length) return;
    function tick() {
      nodes.forEach(function (n) {
        var end = n.dataset.end;
        if (!end) { n.textContent = ''; return; }
        var left = new Date(end.replace('T', ' ').replace(/-/g, '/')) - new Date();
        if (left <= 0) { n.textContent = '已结束'; return; }
        var d = Math.floor(left / 86400000), h = Math.floor(left % 86400000 / 3600000),
            m = Math.floor(left % 3600000 / 60000), s = Math.floor(left % 60000 / 1000);
        n.textContent = (d ? d + '天' : '') + ('0' + h).slice(-2) + ':' + ('0' + m).slice(-2) + ':' + ('0' + s).slice(-2) + ' 后结束';
      });
    }
    tick();
    countdownTimer = setInterval(tick, 1000);
  }

  /* ---------------- 我的订单 ---------------- */
  var orderState = { items: [], lastId: null, size: 10, hasMore: false, loading: false };

  function renderOrders() {
    if (!loggedIn()) {
      renderLoginPrompt();
      return;
    }
    $('#app').innerHTML =
      '<div class="card">' +
        '<div class="spread" style="margin-bottom:8px">' +
          '<div class="h2" style="margin:0">我的订单</div>' +
          '<a class="muted" href="#/me">返回 ›</a>' +
        '</div>' +
        '<div class="muted" id="orderBalance" style="margin-bottom:8px">余额加载中…</div>' +
        '<div id="orderList"><div class="loading">加载中…</div></div>' +
      '</div>';
    refresh();
  }

  /** 余额单独查库：登录态里的哈希不会随余额变化而更新 */
  function loadBalance() {
    var el = $('#orderBalance');
    if (!el) return;
    api.get('/user/balance').then(function (fen) {
      if (el) el.textContent = '账户余额：¥' + fen2yuan(fen || 0);
    }).catch(function () {
      if (el) el.textContent = '';
    });
  }

  var orderPager = createPagedList({
    state: orderState, buttonId: 'moreOrders',
    fetch: function (s) {
      return api.get('/voucher-order/my?size=' + s.size + (s.lastId ? '&lastId=' + s.lastId : ''));
    },
    render: function () { paintOrders(); },
    onError: function (e) {
      var box = $('#orderList');
      if (box) box.innerHTML = '<div class="empty">加载失败：' + esc(e.message) + '</div>';
    }
  });

  function refresh() {
    orderPager.reset();
    orderPager.load(false);
    loadBalance();
  }

  function paintOrders() {
    var box = $('#orderList');
    if (!box) return;
    if (!orderState.items.length) {
      box.innerHTML = '<div class="empty" style="padding:20px 0">还没有订单，去店铺里抢一张券吧</div>';
      return;
    }
    box.innerHTML = orderState.items.map(function (o) {
      var actions = renderActions(o);
      return '<div class="comment" style="align-items:flex-start">' +
        '<div class="comment-main">' +
          '<div class="comment-head">' +
            '<b>' + esc(o.voucherTitle || ('券 #' + o.voucherId)) + '</b>' +
            '<span class="muted">' + esc(o.statusText || '') + '</span>' +
          '</div>' +
          '<div class="muted">订单号 ' + esc(String(o.id)) + ' · ' + esc(fmtTime(o.createTime)) + '</div>' +
          (o.actualValue ? '<div class="muted">抵扣 ¥' + fen2yuan(o.actualValue) +
            (o.payValue ? ' · 实付 ¥' + fen2yuan(o.payValue) : '') + '</div>' : '') +
          actions +
        '</div>' +
      '</div>';
    }).join('') +
      (orderState.hasMore ? '<button class="btn block" id="moreOrders" style="margin:10px 0">加载更多</button>' : '');

    box.querySelectorAll('[data-order-action]').forEach(function (btn) {
      btn.onclick = function () { orderAction(btn); };
    });
    var more = $('#moreOrders');
    if (more) more.onclick = orderPager.loadMore;
  }

  var ACTIONS = {
    1: [['pay', '去支付'], ['cancel', '取消订单']],
    2: [['use', '核销'], ['refund', '申请退款']]
  };

  function renderActions(order) {
    if (order.status === 5) {
      return '<div class="muted" style="margin-top:4px">退款处理中，稍后刷新查看</div>';
    }
    var actions = ACTIONS[order.status];
    if (!actions) return '';
    return '<div class="comment-actions">' + actions.map(function (action) {
      return '<button class="btn text" data-order-id="' + esc(order.id) +
        '" data-order-action="' + action[0] + '"' + (pending.has(String(order.id)) ? ' disabled' : '') +
        '>' + action[1] + '</button>';
    }).join('') + '</div>';
  }

  var ORDER_ACTION_TEXT = {
    pay: '支付成功',
    cancel: '订单已取消',
    use: '核销成功',
    refund: '已提交退款申请'
  };

  function orderAction(btn) {
    var id = btn.dataset.orderId;
    var action = btn.dataset.orderAction;
    if (pending.has(id)) return;
    pending.add(id);
    var page = $('#orderList');
    btn.parentNode.querySelectorAll('button').forEach(function (item) { item.disabled = true; });
    api.post('/voucher-order/' + id + '/' + action, {}).then(function () {
      if (page !== $('#orderList')) return;
      pending.delete(id);
      toast(ORDER_ACTION_TEXT[action]);
      refresh();
      if (action === 'refund') {
        clearTimeout(refundTimer);
        refundTimer = setTimeout(refresh, 12000);
      }
    }).catch(function (e) {
      if (page !== $('#orderList')) return;
      pending.delete(id);
      toast(e.message);
      paintOrders();
    });
  }

  function dispose() {
    clearInterval(countdownTimer);
    clearTimeout(refundTimer);
    orderPager.reset();
    pending.clear();
  }

  return { renderVouchers, renderOrders, dispose };
}
