import {
  Injectable,
  Logger,
  OnModuleDestroy,
  OnModuleInit,
} from '@nestjs/common';
import * as amqp from 'amqp-connection-manager';
import { ConfirmChannel, ConsumeMessage } from 'amqplib';
import { TicketEventMessageHandler } from './ticket-event-message-handler';

const EVENTS_EXCHANGE = 'ticket-platform.events';
const QUEUE_NAME = 'analytics-service.ticket-events';
const DEAD_LETTER_QUEUE = 'analytics-service.ticket-events.dlq';

/**
 * Consumes ticket events one at a time, in the order ticket-service's outbox published them
 * (docs/adr/0001-transactional-outbox-for-ticket-events.md):
 *
 * - prefetch 1: the broker sends the next message only once this one is settled, so a
 *   ticket's cancel is never recorded while its purchase is still being written.
 * - A failing message is retried in place (TicketEventMessageHandler), never requeued, so
 *   nothing overtakes it. A message no retry can fix is nacked, and the queue dead-letters it
 *   to DEAD_LETTER_QUEUE through the default exchange.
 *
 * The queue's dead-letter arguments are part of its declaration: a broker holding the queue
 * from before they existed refuses this declaration (PRECONDITION_FAILED) until the old queue
 * is deleted.
 */
@Injectable()
export class RabbitMqConsumerService implements OnModuleInit, OnModuleDestroy {
  private readonly logger = new Logger(RabbitMqConsumerService.name);
  private connection?: amqp.AmqpConnectionManager;
  private channelWrapper?: amqp.ChannelWrapper;
  private stopping = false;

  constructor(private readonly handler: TicketEventMessageHandler) {}

  onModuleInit() {
    this.connection = amqp.connect([
      process.env.RABBITMQ_URL ?? 'amqp://admin:admin@localhost:5672',
    ]);

    this.channelWrapper = this.connection.createChannel({
      setup: async (channel: ConfirmChannel) => {
        // A retry loop must stop once its channel is gone: the message is redelivered to the
        // next channel, and two loops on one message would record it twice.
        let open = true;
        channel.once('close', () => (open = false));

        await channel.assertExchange(EVENTS_EXCHANGE, 'topic', {
          durable: true,
        });
        await channel.assertQueue(DEAD_LETTER_QUEUE, { durable: true });
        await channel.assertQueue(QUEUE_NAME, {
          durable: true,
          deadLetterExchange: '',
          deadLetterRoutingKey: DEAD_LETTER_QUEUE,
        });
        await channel.bindQueue(
          QUEUE_NAME,
          EVENTS_EXCHANGE,
          'ticket.purchased',
        );
        await channel.bindQueue(
          QUEUE_NAME,
          EVENTS_EXCHANGE,
          'ticket.cancelled',
        );
        await channel.prefetch(1);

        await channel.consume(QUEUE_NAME, (message: ConsumeMessage | null) => {
          this.handler
            .handle(channel, message, () => open && !this.stopping)
            .catch((error: unknown) =>
              // Only reachable if settling the message itself failed (channel gone): the
              // broker redelivers it.
              this.logger.error('Failed to settle ticket event', error),
            );
        });
      },
    });
  }

  /** Resolves once the queues are declared and consuming has started. */
  async ready(): Promise<void> {
    await this.channelWrapper?.waitForConnect();
  }

  async onModuleDestroy() {
    this.stopping = true;
    await this.connection?.close();
  }
}
