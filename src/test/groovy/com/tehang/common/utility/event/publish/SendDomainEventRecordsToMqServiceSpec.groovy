package com.tehang.common.utility.event.publish

import com.tehang.common.TestSpecification
import com.tehang.common.utility.event.DefaultEvent
import com.tehang.common.utility.event.mq.MqConfig
import com.tehang.common.utility.event.mq.MqProducer
import com.tehang.common.utility.event.publish.eventrecord.DomainEventRecord
import com.tehang.common.utility.event.publish.eventrecord.DomainEventRecordJdbcRepository
import com.tehang.common.utility.lock.DistributedLockHelper
import com.tehang.common.utility.time.BjTime
import org.joda.time.DateTimeUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource

class SendDomainEventRecordsToMqServiceSpec extends TestSpecification {

  MqConfig mqConfig = Mock(MqConfig)
  MqProducer mqProducer = Mock(MqProducer)
  DomainEventRecordJdbcRepository eventRecordJdbcRepository = Mock(DomainEventRecordJdbcRepository)
  DistributedLockHelper lockHelper = Mock(DistributedLockHelper)
  SendDomainEventRecordsToMqService service = new SendDomainEventRecordsToMqService(
      mqConfig, mqProducer, eventRecordJdbcRepository, lockHelper)

  def setup() {
    mqConfig.getTopic() >> 'topic-test'
    mqConfig.getEventTagPrefix() >> 'dev1-'
  }

  def "Spring 读取发送窗口配置 #settings 时最多提前 #days 天"() {
    given:
    def context = new AnnotationConfigApplicationContext()
    def properties = ['aliyun.mq.accessKey': 'test', 'aliyun.mq.accessSecretKey': 'test',
                      'aliyun.mq.nameServer': 'test', 'aliyun.mq.main.topic': 'topic-test',
                      'aliyun.mq.main.groupId': 'GID-test', 'aliyun.mq.main.eventTagPrefix': 'dev1-']
    context.environment.propertySources.addFirst(new MapPropertySource('test', properties + settings))
    context.register(MqConfig)
    context.refresh()

    expect:
    context.getBean(MqConfig).maxAdvanceDays == days

    cleanup:
    context.close()

    where:
    settings                               | days
    [:]                                    | 6
    ['aliyun.mq.main.maxAdvanceDays': '0'] | 0
    ['aliyun.mq.main.maxAdvanceDays': '3'] | 3
  }

  def "sendDomainEventRecords发送MQ时使用eventType和eventKey派生MessageKey"() {
    given:
    def event = new DefaultEvent('FlightBookingCompleted')
    event.key = 'order-1'
    def record = DomainEventRecord.create(event, null, 'GID-test')

    when:
    service.sendDomainEventRecords()

    then:
    1 * eventRecordJdbcRepository.findAllByWaitSend() >> [record]
    1 * lockHelper.withLock(record.id, _ as Runnable) >> { String lockId, Runnable runnable -> runnable.run() }
    1 * eventRecordJdbcRepository.isWaitSend(record.id) >> true
    1 * mqProducer.sendToQueue('topic-test', 'dev1-FlightBookingCompleted',
        'FlightBookingCompleted_order-1', record.body, null)
    1 * eventRecordJdbcRepository.updateOnSendSuccess(record)
  }
  def "发送窗口为 #days 天时，计划时间 #plannedTime 按预期传给 MQ"() {
    given:
    def now = BjTime.parse('2026-12-28 10:00:00.123')
    DateTimeUtils.setCurrentMillisFixed(now.innerTime.millis)
    mqConfig.getMaxAdvanceDays() >> days
    def deliverTime = plannedTime ? BjTime.parse(plannedTime) : null
    def record = DomainEventRecord.create(new DefaultEvent('BookingExpired'), deliverTime, 'GID-test')
    def expectedTime = immediate ? null : deliverTime.innerTime.millis

    when:
    service.sendDomainEventRecords()

    then:
    (days > 0 ? 1 : 0) * eventRecordJdbcRepository.findReadyToSend(now.plusDays(days)) >> [record]
    (days > 0 ? 0 : 1) * eventRecordJdbcRepository.findAllByWaitSend() >> [record]
    1 * lockHelper.withLock(record.id, _ as Runnable) >> { String id, Runnable action -> action.run() }
    1 * eventRecordJdbcRepository.isWaitSend(record.id) >> true
    1 * mqProducer.sendToQueue('topic-test', 'dev1-BookingExpired', _, record.body, expectedTime)
    1 * eventRecordJdbcRepository.updateOnSendSuccess(record)

    cleanup:
    DateTimeUtils.setCurrentMillisSystem()

    where:
    days | plannedTime               | immediate
    6    | null                      | true
    6    | '2026-12-28 10:00:00.122' | true
    6    | '2026-12-28 10:00:00.123' | true
    6    | '2026-12-28 10:00:00.124' | false
    6    | '2027-01-03 10:00:00.123' | false
    0    | '2026-12-28 10:00:00.122' | false
    -1   | '2027-03-28 10:00:00.123' | false
  }

  def "进入发送窗口后加锁发现已发送，跳过投递"() {
    given:
    mqConfig.getMaxAdvanceDays() >> 6
    def record = DomainEventRecord.create(new DefaultEvent('BookingExpired'), BjTime.now().plusDays(5), 'GID-test')

    when:
    service.sendDomainEventRecords()

    then:
    1 * eventRecordJdbcRepository.findReadyToSend(_) >> [record]
    1 * lockHelper.withLock(record.id, _ as Runnable) >> { String id, Runnable action -> action.run() }
    1 * eventRecordJdbcRepository.isWaitSend(record.id) >> false
    0 * mqProducer._
    0 * eventRecordJdbcRepository._
  }
}
