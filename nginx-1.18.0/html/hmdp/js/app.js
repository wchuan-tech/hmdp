/**
 * 黑马点评前端（无依赖版）。
 * 所有请求都走 /api 前缀，由 nginx 去掉前缀后转发到 127.0.0.1:8081。
 */
(function () {
    'use strict';

    var API = '/api';
    var TOKEN_KEY = 'hmdp_token';

    var state = {
        token: localStorage.getItem(TOKEN_KEY) || '',
        user: null,
        typeId: null,
        shopId: null
    };

    var content = document.getElementById('content');

    /* ================= 基础工具 ================= */

    function $(selector) {
        return document.querySelector(selector);
    }

    function escapeHtml(value) {
        return String(value == null ? '' : value).replace(/[&<>"']/g, function (ch) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch];
        });
    }

    function toast(message, isError) {
        var el = $('#toast');
        el.textContent = message;
        el.className = 'toast show' + (isError ? ' error' : '');
        clearTimeout(el._timer);
        el._timer = setTimeout(function () { el.className = 'toast'; }, 2600);
    }

    /**
     * 统一请求封装：带 token、处理 401、拆 Result 包装。
     * 后端返回 {success, errorMsg, data, total}，这里直接返回 data。
     */
    function api(path, options) {
        options = options || {};
        var headers = Object.assign({ 'Content-Type': 'application/json' }, options.headers || {});
        if (state.token) {
            headers['authorization'] = state.token;
        }
        var init = Object.assign({}, options, { headers: headers });

        return fetch(API + path, init).then(function (res) {
            if (res.status === 401) {
                clearLogin();
                showLogin();
                throw new Error('请先登录');
            }
            return res.json().catch(function () { return null; }).then(function (body) {
                if (!body) {
                    throw new Error('服务端返回异常（HTTP ' + res.status + '）');
                }
                if (body.success === false) {
                    throw new Error(body.errorMsg || '请求失败');
                }
                return body.data;
            });
        });
    }

    function thumb(text, extraClass) {
        var ch = String(text || '店').trim().charAt(0) || '店';
        return '<div class="thumb ' + (extraClass || '') + '">' + escapeHtml(ch) + '</div>';
    }

    /* ================= 登录 ================= */

    function showLogin() {
        $('#mask').classList.add('show');
        $('#loginModal').classList.add('show');
    }

    function hideLogin() {
        $('#mask').classList.remove('show');
        $('#loginModal').classList.remove('show');
    }

    function clearLogin() {
        state.token = '';
        state.user = null;
        localStorage.removeItem(TOKEN_KEY);
        renderUserArea();
    }

    function loadMe() {
        if (!state.token) {
            state.user = null;
            return Promise.resolve();
        }
        return api('/user/me').then(function (user) {
            state.user = user;
        }).catch(function () {
            state.user = null;
        });
    }

    function renderUserArea() {
        var area = $('#userArea');
        if (state.user) {
            area.innerHTML =
                '<span class="hello">你好，' + escapeHtml(state.user.nickName || '用户') + '</span>' +
                '<button class="ghost" id="btnProfile">我的</button>' +
                '<button class="ghost" id="btnLogout">退出</button>';
            $('#btnProfile').onclick = renderProfile;
            $('#btnLogout').onclick = doLogout;
        } else {
            area.innerHTML = '<button class="primary" id="btnLogin">登录 / 注册</button>';
            $('#btnLogin').onclick = showLogin;
        }
    }

    function doLogout() {
        api('/user/logout', { method: 'POST' }).catch(function () { /* 忽略登出失败 */ })
            .then(function () {
                clearLogin();
                toast('已退出登录');
            });
    }

    function sendCode() {
        var phone = $('#phone').value.trim();
        if (!/^1[3-9]\d{9}$/.test(phone)) {
            toast('手机号格式不正确', true);
            return;
        }
        api('/user/code?phone=' + encodeURIComponent(phone), { method: 'POST' })
            .then(function () { toast('验证码已发送，请查看后端控制台日志'); })
            .catch(function (e) { toast(e.message, true); });
    }

    function doLogin() {
        var phone = $('#phone').value.trim();
        var code = $('#code').value.trim();
        if (!code) {
            toast('请输入验证码', true);
            return;
        }
        api('/user/login', { method: 'POST', body: JSON.stringify({ phone: phone, code: code }) })
            .then(function (token) {
                state.token = token;
                localStorage.setItem(TOKEN_KEY, token);
                return loadMe();
            })
            .then(function () {
                renderUserArea();
                hideLogin();
                toast('登录成功');
                if (state.shopId) {
                    openShop(state.shopId);
                } else if (state.typeId) {
                    selectType(state.typeId);
                }
            })
            .catch(function (e) { toast(e.message, true); });
    }

    /* ================= 分类与店铺 ================= */

    function loadTypes() {
        var list = $('#typeList');
        api('/shop-type/list').then(function (types) {
            if (!types || !types.length) {
                list.innerHTML = '<li>暂无分类</li>';
                content.innerHTML = '<p class="empty">没有店铺分类数据</p>';
                return;
            }
            list.innerHTML = types.map(function (t) {
                return '<li data-id="' + t.id + '">' + escapeHtml(t.name) + '</li>';
            }).join('');
            Array.prototype.forEach.call(list.querySelectorAll('li'), function (li) {
                li.onclick = function () { selectType(Number(li.dataset.id)); };
            });
            selectType(Number(types[0].id));
        }).catch(function (e) {
            content.innerHTML = '<p class="empty">加载分类失败：' + escapeHtml(e.message) + '</p>';
        });
    }

    function selectType(typeId) {
        state.typeId = typeId;
        state.shopId = null;
        Array.prototype.forEach.call(document.querySelectorAll('#typeList li'), function (li) {
            li.classList.toggle('active', Number(li.dataset.id) === typeId);
        });
        content.innerHTML = '<p class="empty">加载中…</p>';
        api('/shop/of/type?typeId=' + typeId + '&current=1')
            .then(renderShops)
            .catch(function (e) {
                content.innerHTML = '<p class="empty">加载店铺失败：' + escapeHtml(e.message) + '</p>';
            });
    }

    function renderShops(shops) {
        if (!shops || !shops.length) {
            content.innerHTML = '<p class="empty">该分类下暂无店铺</p>';
            return;
        }
        content.innerHTML =
            '<div class="section-head"><h2>店铺列表</h2><span>共 ' + shops.length + ' 家</span></div>' +
            '<div class="grid">' + shops.map(shopCard).join('') + '</div>';
        Array.prototype.forEach.call(content.querySelectorAll('.shop-card'), function (card) {
            card.onclick = function () { openShop(Number(card.dataset.id)); };
        });
    }

    function shopCard(shop) {
        var score = shop.score ? (shop.score / 10).toFixed(1) : '—';
        return '<article class="shop-card" data-id="' + shop.id + '">' +
            thumb(shop.name) +
            '<div class="shop-body">' +
            '<h3>' + escapeHtml(shop.name) + '</h3>' +
            '<p class="meta">' + escapeHtml(shop.area || '') + ' · 人均 ¥' + (shop.avgPrice || 0) + '</p>' +
            '<p class="meta">' + escapeHtml(shop.address || '') + '</p>' +
            '<div class="tags"><span class="tag score">' + score + ' 分</span>' +
            '<span class="tag">已售 ' + (shop.sold || 0) + '</span>' +
            '<span class="tag">' + escapeHtml(shop.openHours || '营业中') + '</span></div>' +
            '</div></article>';
    }

    /* ================= 店铺详情与秒杀 ================= */

    function openShop(id) {
        state.shopId = id;
        content.innerHTML = '<p class="empty">加载中…</p>';
        api('/shop/' + id).then(function (shop) {
            return api('/voucher/list/' + id).catch(function () { return []; })
                .then(function (vouchers) { renderShopDetail(shop, vouchers || []); });
        }).catch(function (e) {
            content.innerHTML = '<p class="empty">加载店铺失败：' + escapeHtml(e.message) + '</p>';
        });
    }

    function renderShopDetail(shop, vouchers) {
        var score = shop.score ? (shop.score / 10).toFixed(1) : '—';
        content.innerHTML =
            '<button class="back" id="btnBack">← 返回列表</button>' +
            '<section class="detail">' +
            '<div class="detail-head">' + thumb(shop.name, 'lg') +
            '<div><h2>' + escapeHtml(shop.name) + '</h2>' +
            '<p class="meta">' + escapeHtml(shop.area || '') + ' · ' + escapeHtml(shop.address || '') + '</p>' +
            '<p class="meta">营业时间 ' + escapeHtml(shop.openHours || '—') +
            '　人均 ¥' + (shop.avgPrice || 0) + '　' + score + ' 分</p></div></div>' +
            '<h3 class="sub-title">优惠券</h3>' +
            '<div class="voucher-list">' +
            (vouchers.length ? vouchers.map(voucherCard).join('') : '<p class="empty">该店暂无可用优惠券</p>') +
            '</div></section>';

        $('#btnBack').onclick = function () { selectType(state.typeId); };

        Array.prototype.forEach.call(content.querySelectorAll('.buy'), function (btn) {
            btn.onclick = function () { seckill(Number(btn.dataset.id), btn); };
        });
    }

    function voucherCard(v) {
        var isSeckill = v.type === 1;
        var stock = (v.stock == null) ? '—' : v.stock;
        return '<div class="voucher">' +
            '<div class="voucher-left"><strong>¥' + (v.payValue || 0) + '</strong>' +
            '<span>' + (isSeckill ? '秒杀券' : '普通券') + '</span></div>' +
            '<div class="voucher-main"><h4>' + escapeHtml(v.title || '') + '</h4>' +
            '<p class="meta">' + escapeHtml(v.subTitle || '') + '</p>' +
            '<p class="meta">' + escapeHtml(v.rules || '') + '</p>' +
            '<p class="meta">剩余库存：' + stock + '</p></div>' +
            '<div class="voucher-action">' +
            '<button class="primary buy" data-id="' + v.id + '">' +
            (isSeckill ? '立即抢购' : '查看') + '</button></div></div>';
    }

    function seckill(voucherId, btn) {
        if (!state.user) {
            showLogin();
            return;
        }
        var label = btn.textContent;
        btn.disabled = true;
        btn.textContent = '抢购中…';
        api('/voucher-order/seckill/' + voucherId, { method: 'POST' })
            .then(function (orderId) {
                toast('抢购成功，订单号 ' + orderId);
                setTimeout(function () { openShop(state.shopId); }, 600);
            })
            .catch(function (e) {
                toast(e.message, true);
            })
            .then(function () {
                btn.disabled = false;
                btn.textContent = label;
            });
    }

    /* ================= 个人中心 ================= */

    function renderProfile() {
        if (!state.user) {
            showLogin();
            return;
        }
        content.innerHTML = '<p class="empty">加载中…</p>';
        api('/user/sign/count', { method: 'POST' }).catch(function () { return 0; })
            .then(function (count) {
                content.innerHTML =
                    '<section class="detail">' +
                    '<div class="detail-head">' + thumb(state.user.nickName, 'lg') +
                    '<div><h2>' + escapeHtml(state.user.nickName || '用户') + '</h2>' +
                    '<p class="meta">用户 ID：' + state.user.id + '</p>' +
                    '<p class="meta">本月连续签到：' + (count || 0) + ' 天</p></div></div>' +
                    '<div class="actions">' +
                    '<button class="primary" id="btnSign">今日签到</button>' +
                    '<button class="ghost" id="btnBack2">返回店铺</button></div>' +
                    '</section>';

                $('#btnSign').onclick = function () {
                    api('/user/sign', { method: 'POST' })
                        .then(function () { toast('签到成功'); renderProfile(); })
                        .catch(function (e) { toast(e.message, true); });
                };
                $('#btnBack2').onclick = function () { selectType(state.typeId); };
            });
    }

    /* ================= 启动 ================= */

    $('#sendCode').onclick = sendCode;
    $('#doLogin').onclick = doLogin;
    $('#cancelLogin').onclick = hideLogin;
    $('#mask').onclick = hideLogin;

    loadMe().then(function () {
        renderUserArea();
        loadTypes();
    });
})();
