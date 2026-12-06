# 启用轻账匿名反馈

1. 用你的开发者 Google 账号新建一个 Google Apps Script 项目。把 [安装脚本](../tools/setup-feedback.gs) 全部粘贴到编辑器，如需转发到特定邮箱可在「项目设置 → 脚本属性」配置 `qingzhangFeedbackRecipient`（未设置时默认使用脚本所有者的 Gmail 地址）；保存后选择 `setupQingZhangFeedback`，点「运行」并完成 Google 授权。项目授权用于创建表单、设置提交触发器和转发反馈邮件。[Google Apps Script](https://script.google.com/)
2. 从执行日志打开「表单编辑地址」，点击「发布」，把填写者的常规访问权限设为「知道链接的任何人」。发布后复制**填写链接**。[Google 表单发布说明](https://support.google.com/docs/answer/2839588?hl=zh-Hans)
3. 用未登录 Google 的浏览器打开填写链接，提交一条测试反馈，确认收件邮箱收到了正文。表单的「回复」页也会保留提交记录。

在项目的 `gradle.properties` 配置完整的公开填写链接及两个问题的数字编号。可在填写页生成的预填链接中查看 `entry.<编号>`。更换表单或重建问题后同步更新编号。

```properties
qingzhangFeedbackFormUrl=https://docs.google.com/forms/d/e/表单的公开编号/viewform
qingzhangFeedbackContentEntry=1269361530
qingzhangFeedbackContactEntry=2073899096
```

「设置 → 意见反馈」直接在应用内填写，再向 Google 表单提交。填写页的确认语使用「已收到你的反馈，谢谢！」，应用根据这个确认语显示提交成功。联系方式选填。
